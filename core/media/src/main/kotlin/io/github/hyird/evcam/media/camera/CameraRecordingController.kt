package io.github.hyird.evcam.media.camera

import android.content.Context
import android.os.SystemClock
import io.github.hyird.evcam.media.jni.NativeCompositor
import io.github.hyird.evcam.media.jni.NativeMetricsSnapshot
import io.github.hyird.evcam.media.playback.PlaybackCacheMaintainer
import io.github.hyird.evcam.media.recording.EncoderHistory
import io.github.hyird.evcam.media.recording.EncoderSelector
import io.github.hyird.evcam.media.recording.EncodingProfiles
import io.github.hyird.evcam.media.recording.RecordingMetrics
import io.github.hyird.evcam.media.recording.RecordingStage
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.RecordingConfig
import io.github.hyird.evcam.platform.settings.StorageCleanupSettings
import io.github.hyird.evcam.platform.storage.StoragePathHelper
import io.github.hyird.evcam.platform.storage.StoragePathHelper.RecordingTarget
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext

/** One request may outlive several writers. Only the control dispatcher changes ownership. */
internal class CameraRecordingController(
    private val context: Context,
    private val native: NativeCompositor,
    private val control: CoroutineScope,
    private val wake: () -> Unit,
) {
    private val segments = PlaybackCacheMaintainer.SegmentListener(context)
    private val encoders = EncoderSelector(history)
    private val machine = RecordingStateMachine<RecordingSession>()
    private val session get() = machine.session
    private val lifetime = RecordingAccess.lifetime
    private var released: Deferred<Unit>? = null
    private var probe: Deferred<StoragePreparation?>? = null
    private val route = RecordingRoute(StoragePathHelper.preferredLocation(context))
    private var reserve = StorageCleanupSettings.reservedSpaceBytes(context)
    private var nextProbe = 0L

    val phase get() = machine.phase(progress?.phase, lifetime.retiring)
    val notice get() = machine.notice(phase)
    val progress get() = session?.progress
    val profile get() = session?.profile
    val segment get() = session?.segment ?: 0
    val bitrate get() = session?.bitrate ?: 0
    val location get() = session?.destinations?.active?.location
    val fallingBack get() = route.preferred == StorageLocation.USB && location == StorageLocation.INTERNAL

    fun destinationState(): RecordingDestinationState? {
        val targets = session?.destinations ?: return null
        return RecordingDestinationState(
            when (route.preferred) {
                StorageLocation.INTERNAL -> RecordingStorage.INTERNAL
                StorageLocation.USB -> RecordingStorage.USB
                StorageLocation.PUBLIC_DCIM -> RecordingStorage.PUBLIC_DCIM
            },
            targets.pending?.directory?.absolutePath,
            targets.active?.directory?.absolutePath,
            fallingBack,
        )
    }

    fun settingsChanged() {
        cancelProbe()
        session?.preparedSegment = -1
        machine.invalidatePreparation()
        nextProbe = 0
    }

    fun storageChanged(ejectedRoot: String?) {
        settingsChanged()
        if (ejectedRoot == null) {
            route.refresh(StoragePathHelper.preferredLocation(context))
            reserve = StorageCleanupSettings.reservedSpaceBytes(context)
            return
        }
        val active = session ?: return
        active.confirmDestination(native.metrics())
        if (route.eject(ejectedRoot, active.current, active.destination, SystemClock.elapsedRealtime()) ||
            route.affected(ejectedRoot, active.destinations.attempt)) {
            route.usbFailed(SystemClock.elapsedRealtime())
            AppLog.w(TAG, "USB removed ($ejectedRoot), interrupting recording on ${active.current.directory}")
            finish()
            retry(RecordingNotice.UsbRemoved, 0)
        } else if (route.affected(ejectedRoot, active.destination)) {
            // Withdraw a previously queued switch immediately, before the next sync sample.
            AppLog.i(TAG, "USB removed ($ejectedRoot), withdrawing queued switch to ${active.destination.directory}")
            active.withdrawSwitch()
        }
    }

    suspend fun poll(config: RecordingConfig, slots: List<CameraSlot>, metrics: NativeMetricsSnapshot, now: Long) {
        if (slots.none { it.live }) {
            finish()
            machine.retry(RecordingNotice.WaitingForCamera, null)
            return
        }
        val current = session
        if (current == null) {
            if (lifetime.available && (probe != null || machine.canPrepare(now))) start(config, slots, now)
            return
        }
        current.confirmDestination(metrics)
        val stats = metrics.recording()
        val fault = if (metrics.active) current.progress.update(now, stats) else metrics.fault
        val overloaded = metrics.active && fault == RecordingStage.NONE && current.profile.dual && current.progress.overloaded
        if (!metrics.active || fault != RecordingStage.NONE || overloaded) {
            val error = if (!metrics.active) native.recordingError() else ""
            AppLog.w(TAG, "Interrupt $fault dualOverload=$overloaded ${current.current.directory}: $stats $error")
            finish(fault)
            when {
                fault == RecordingStage.PREVIOUS_DESTINATION -> retry(RecordingNotice.SaveFailed, 0)
                fault.storage -> storageFailure(current.destinations.attempt, fault == RecordingStage.PUBLISH)
                fault == RecordingStage.CAPTURE || fault == RecordingStage.PRESENT ->
                    retry(RecordingNotice.WriteStalled, 0)
                else -> encoderFailure(
                    if (!metrics.active || overloaded) EncoderFailureCause.INTERRUPTED else EncoderFailureCause.STALLED,
                    fault, overloaded,
                )
            }
            return
        }
        if (!updateStorage(current, config, stats, now)) return
        current.configureNext(config.segmentDurationMs, reserve)
        current.update(stats, slots, now)
    }

    private fun cancelProbe() {
        probe?.cancel()
        probe = null
    }

    // A probe never waits in the mailbox. Its result is accepted at the next poll only if
    // the request, storage generation and configuration are still current.
    private fun prepare(config: RecordingConfig, now: Long, fps: Int, current: RecordingSession?, plan: RecordingMetrics?) {
        val location = route.target(now)
        val checked = current?.current
        val destination = current?.destination
        val excludedUsb = route.excludedDirectory(now)
        val reserved = reserve
        probe = control.async {
            if (encoders.selected == null) {
                val discoverStart = SystemClock.elapsedRealtime()
                val profiles = withContext(Dispatchers.IO) {
                    EncodingProfiles(config.size.width, config.size.height, fps, config.codec).discover()
                }
                val count = profiles.size
                encoders.discovered(profiles)
                val first = encoders.selected
                AppLog.perf(
                    TAG,
                    "discoverEncoders",
                    SystemClock.elapsedRealtime() - discoverStart,
                    "size=${config.size.width}x${config.size.height} codec=${config.codec} found=$count selected=${first?.codecName ?: "none"} dual=${first?.dual ?: false}",
                )
            }
            val profile = encoders.selected ?: return@async null
            StoragePreparation.prepare(context, location, checked, destination, excludedUsb,
                maxOf(profile.bitrate, plan?.bitrate ?: 0), config.segmentDurationMs, reserved, plan, segments.latest)
        }.also { job -> job.invokeOnCompletion { if (it == null) wake() } }
    }

    private fun verified(result: StoragePreparation) {
        if (result.publication == true && route.publicationVerified(result.target)) {
            AppLog.i(TAG, "USB publication recovered; retrying retained recordings")
            PlaybackCacheMaintainer.recover(context)
        }
    }

    private fun quarantine(target: RecordingTarget, now: Long) {
        route.publicationFailed(target, now)
        AppLog.w(TAG, "USB publication failed: ${target.directory}, cooldown=${RecordingRoute.PUBLICATION_COOLDOWN_MS}ms")
    }

    private fun scheduleProbe(now: Long, target: RecordingTarget) {
        nextProbe = if (route.preferred == StorageLocation.USB || target.location == StorageLocation.USB)
            now + PROBE_MS else Long.MAX_VALUE
    }

    private suspend fun updateStorage(current: RecordingSession, config: RecordingConfig, stats: RecordingMetrics, now: Long): Boolean {
        val pending = probe
        if (pending != null) {
            if (!pending.isCompleted) return true
            probe = null
            val result = requireNotNull(pending.await())
            if (result.checked != current.current) {
                current.preparedSegment = -1
                nextProbe = 0
            } else if (!result.writable) {
                AppLog.w(TAG, "Active recording storage unwritable: ${current.current.directory}")
                finish()
                storageFailure(current.current)
                return false
            } else {
                verified(result)
                // Never truncate a valid segment or queue an untested alternative.
                current.destination = if (!result.ready && result.target.location == StorageLocation.USB &&
                    result.target != current.current) {
                    if (result.publication == false) {
                        quarantine(result.target, now)
                    } else {
                        AppLog.w(TAG, "Deferred USB switch: ${result.target.directory} not ready, staying on ${current.current.location}")
                        route.usbFailed(now)
                    }
                    current.current
                } else result.target
                scheduleProbe(now, current.destination)
            }
        }
        val reserveNext = reserve > 0 && stats.remainingMs in 0..PROBE_MS && current.preparedSegment != stats.segmentIndex
        if (now >= nextProbe || reserveNext) {
            if (reserveNext) current.preparedSegment = stats.segmentIndex
            prepare(config, now, current.profile.rateHint, current, if (reserveNext) stats else null)
        }
        return true
    }

    private suspend fun start(config: RecordingConfig, slots: List<CameraSlot>, now: Long) {
        val pending = probe
        if (pending == null) {
            machine.preparing()
            prepare(config, now, slots.maxOf { it.rateHint }, null, null)
            return
        }
        if (!pending.isCompleted) return
        probe = null
        val prepared = pending.await()
        if (prepared == null) {
            AppLog.e(TAG, "No supported encoder for ${config.size.width}x${config.size.height} codec=${config.codec}")
            retry(RecordingNotice.UnsupportedEncoder(config.size.width, config.size.height), RETRY_MS)
            return
        }
        val target = prepared.target
        verified(prepared)
        if (!prepared.ready) {
            storageFailure(target, prepared.publication == false)
            return
        }
        val profile = requireNotNull(encoders.selected)
        if (!lifetime.begin()) {
            machine.invalidatePreparation()
            return
        }
        var started = false
        val fault = try {
            native.startRecording(target.directory, profile, config.segmentDurationMs, System.currentTimeMillis(), reserve, segments)
                .also { started = it == RecordingStage.NONE }
        } finally {
            if (!started) lifetime.end()
        }
        if (!started) {
            AppLog.e(TAG, "Start failed $fault: ${profile.codecName} ${profile.width}×${profile.height}")
            when {
                fault.storage -> storageFailure(target, fault == RecordingStage.PUBLISH)
                fault == RecordingStage.CAPTURE -> retry(RecordingNotice.WriteStalled, RETRY_MS)
                else -> encoderFailure(EncoderFailureCause.START_FAILED, fault)
            }
            return
        }
        AppLog.i(TAG, "Started ${profile.codecName} dual=${profile.dual} ${profile.width}×${profile.height} hint=${profile.rateHint} target=${target.location}")
        scheduleProbe(now, target)
        machine.started(RecordingSession(profile, target, native, SystemClock.elapsedRealtime(), config.segmentDurationMs, reserve))
    }

    private fun storageFailure(target: RecordingTarget, publication: Boolean = false) {
        if (target.location == StorageLocation.USB) {
            StoragePathHelper.clearCache()
            val now = SystemClock.elapsedRealtime()
            if (publication) quarantine(target, now) else route.usbFailed(now)
            retry(RecordingNotice.UsbUnwritable, 0)
        } else retry(RecordingNotice.StorageUnavailable, RETRY_MS)
    }

    private fun encoderFailure(reason: EncoderFailureCause, fault: RecordingStage, overloaded: Boolean = false) {
        val failure = encoders.failure(reason, fault, overloaded)
        if (failure == null) {
            retry(RecordingNotice.WriteStalled, RETRY_MS)
            return
        }
        retry(failure, if (failure.recovery == EncoderRecovery.EXHAUSTED) RETRY_MS else 0)
    }

    private fun retry(reason: RecordingNotice, delay: Long) {
        machine.retry(reason, if (delay == 0L) null else SystemClock.elapsedRealtime() + delay)
        AppLog.w(TAG, "Recording recovery: $reason, delay=$delay")
    }

    fun stop() {
        if (session != null) AppLog.i(TAG, "Recording stop requested")
        finish()
        encoders.reset()
    }

    private fun finish(interruptedAt: RecordingStage = RecordingStage.NONE) {
        cancelProbe()
        val retiring = machine.detach() ?: return
        retiring.confirmDestination(native.metrics())
        val target = retiring.destinations.attempt
        RecordingAccess.reportDestination(null)
        released = lifetime.retire(control, native::stopRecording) { fault ->
            if (fault != RecordingStage.NONE) {
                if (fault == RecordingStage.PREVIOUS_DESTINATION) {
                    val previous = retiring.destinations.previous
                    AppLog.e(TAG, "Previous segment failed to publish: ${previous?.directory}")
                    if (previous != null) route.publicationFailed(previous, SystemClock.elapsedRealtime(), previous = true)
                } else {
                    AppLog.e(TAG, "Recording drain failed at $fault target=${target.location}")
                }
                if (fault == RecordingStage.PUBLISH && interruptedAt != fault && target.location == StorageLocation.USB) {
                    quarantine(target, SystemClock.elapsedRealtime())
                }
            }
            wake()
        }
    }

    suspend fun awaitInputsReleased(onSlow: () -> Unit) { released?.awaitEncoderRelease(onSlow) }

    private companion object {
        const val TAG = "CameraRecording"
        const val RETRY_MS = 5_000L
        const val PROBE_MS = 5_000L
        val history = EncoderHistory()
    }
}
