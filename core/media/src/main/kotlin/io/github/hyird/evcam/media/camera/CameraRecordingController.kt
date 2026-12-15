package io.github.hyird.evcam.media.camera

import android.content.Context
import android.os.SystemClock
import io.github.hyird.evcam.domain.camera.RecordingPhase
import io.github.hyird.evcam.media.jni.NativeCompositor
import io.github.hyird.evcam.media.jni.NativeMetricsSnapshot
import io.github.hyird.evcam.media.playback.PlaybackCacheMaintainer
import io.github.hyird.evcam.media.recording.EncoderHistory
import io.github.hyird.evcam.media.recording.EncodingProfile
import io.github.hyird.evcam.media.recording.EncodingProfiles
import io.github.hyird.evcam.media.recording.RecordingMetrics
import io.github.hyird.evcam.media.recording.RecordingProgress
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
import java.util.Locale

/** One request may outlive several writers. Only the control dispatcher changes ownership. */
internal class CameraRecordingController(
    private val context: Context,
    private val native: NativeCompositor,
    private val control: CoroutineScope,
    private val wake: () -> Unit,
) {
    private val segments = PlaybackCacheMaintainer.SegmentListener(context)
    private var encoders = ArrayDeque<EncodingProfile>()
    private var session: Session? = null
    private var released: Deferred<Unit>? = null
    private var probe: Deferred<StoragePreparation?>? = null
    private var retryAt = 0L
    private var changePending = false
    private var encoderFailures = 0
    private val route = RecordingRoute(StoragePathHelper.preferredLocation(context))
    private var reserve = StorageCleanupSettings.reservedSpaceBytes(context)
    private var nextProbe = 0L

    var finalizing = false
        private set
    var phase = RecordingPhase.IDLE
        private set
    var notice: RecordingNotice? = null
        private set
    val progress get() = session?.progress
    val profile get() = session?.profile
    val segment get() = session?.segment ?: 0
    val bitrate get() = session?.bitrate ?: 0
    val location get() = session?.current?.location
    val fallingBack get() = route.preferred == StorageLocation.USB && location == StorageLocation.INTERNAL

    fun settingsChanged() {
        cancelProbe()
        session?.preparedSegment = -1
        changePending = true
        nextProbe = 0
        retryAt = 0
    }

    fun storageChanged(ejectedRoot: String?) {
        settingsChanged()
        if (ejectedRoot == null) {
            route.refresh(StoragePathHelper.preferredLocation(context))
            reserve = StorageCleanupSettings.reservedSpaceBytes(context)
            return
        }
        val active = session ?: return
        active.confirmDestination()
        if (route.eject(ejectedRoot, active.current, active.destination, SystemClock.elapsedRealtime())) {
            AppLog.w(TAG, "USB removed ($ejectedRoot), interrupting recording on ${active.current.directory}")
            finish()
            retry(RecordingNotice.UsbRemoved, 0)
        } else if (route.affected(ejectedRoot, active.destination)) {
            // Withdraw a previously queued switch immediately, before the next sync sample.
            AppLog.i(TAG, "USB removed ($ejectedRoot), withdrawing queued switch to ${active.destination.directory}")
            active.destination = active.current
            active.configureNext()
        }
    }

    suspend fun poll(config: RecordingConfig, slots: List<CameraSlot>, metrics: NativeMetricsSnapshot, now: Long) {
        if (slots.none { it.live }) {
            finish()
            phase = RecordingPhase.RECOVERING
            notice = RecordingNotice.WaitingForCamera
            return
        }
        val current = session
        if (current == null) {
            if (now >= retryAt && lifetime.available) start(config, slots, now)
            return
        }
        current.confirmDestination()
        val stats = metrics.recording()
        val fault = if (metrics.active) current.progress.update(now, stats) else metrics.fault
        val overloaded = current.profile.dual && current.progress.overloaded
        if (!metrics.active || fault != RecordingStage.NONE || overloaded) {
            val error = if (!metrics.active) native.recordingError() else ""
            AppLog.w(TAG, "Interrupt $fault dualOverload=$overloaded ${current.current.directory}: $stats $error")
            finish(fault)
            when {
                fault == RecordingStage.PREVIOUS_DESTINATION -> retry(RecordingNotice.SaveFailed, 0)
                fault.storage -> storageFailure(current.current, fault == RecordingStage.PUBLISH)
                fault == RecordingStage.CAPTURE || fault == RecordingStage.PRESENT ->
                    retry(RecordingNotice.WriteStalled, 0)
                else -> encoderFailure(
                    if (!metrics.active || overloaded) EncoderFailureCause.INTERRUPTED else EncoderFailureCause.STALLED,
                    fault,
                )
            }
            return
        }
        if (!updateStorage(current, config, stats, now)) return
        phase = current.progress.phase
        if (phase == RecordingPhase.RECORDING && now - current.progress.startedAt >= RETRY_MS) encoderFailures = 0
        notice = when (phase) {
            RecordingPhase.STARTING -> RecordingNotice.WaitingForFrame
            RecordingPhase.RECOVERING -> RecordingNotice.WriteStalled
            else -> null
        }
        current.update(config, stats, slots, now)
    }

    private fun cancelProbe() {
        probe?.cancel()
        probe = null
    }

    // A probe never waits in the mailbox. Its result is accepted at the next poll only if
    // the request, storage generation and configuration are still current.
    private fun prepare(config: RecordingConfig, now: Long, fps: Int, current: Session?, plan: RecordingMetrics?) {
        val location = route.target(now)
        val checked = current?.current
        val destination = current?.destination
        val excludedUsb = route.excludedDirectory(now)
        val reserved = reserve
        probe = control.async {
            if (encoders.isEmpty()) {
                val discoverStart = SystemClock.elapsedRealtime()
                val profiles = withContext(Dispatchers.IO) {
                    EncodingProfiles(config.size.width, config.size.height, fps, config.codec).discover()
                }
                encoders = history.filter(profiles)
                val first = encoders.firstOrNull()
                AppLog.perf(
                    TAG,
                    "discoverEncoders",
                    SystemClock.elapsedRealtime() - discoverStart,
                    "size=${config.size.width}x${config.size.height} codec=${config.codec} found=${encoders.size} selected=${first?.codecName ?: "none"} dual=${first?.dual ?: false}",
                )
            }
            val profile = encoders.firstOrNull() ?: return@async null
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

    private suspend fun updateStorage(current: Session, config: RecordingConfig, stats: RecordingMetrics, now: Long): Boolean {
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
            if (phase == RecordingPhase.IDLE) {
                phase = RecordingPhase.STARTING
                notice = RecordingNotice.WaitingForFrame
            }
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
        val profile = encoders.first()
        if (!lifetime.begin()) return
        var started = false
        try {
            started = native.startRecording(target.directory, profile, config.segmentDurationMs, System.currentTimeMillis(), reserve, segments)
        } finally {
            if (!started) lifetime.end()
        }
        if (!started) {
            val fault = native.metrics().fault
            AppLog.e(TAG, "Start failed $fault: ${profile.codecName} ${profile.width}×${profile.height}: ${native.recordingError()}")
            when {
                fault.storage -> storageFailure(target, fault == RecordingStage.PUBLISH)
                fault == RecordingStage.CAPTURE -> retry(RecordingNotice.WriteStalled, RETRY_MS)
                else -> encoderFailure(EncoderFailureCause.START_FAILED, fault)
            }
            return
        }
        AppLog.i(TAG, "Started ${profile.codecName} dual=${profile.dual} ${profile.width}×${profile.height} hint=${profile.rateHint} target=${target.location}")
        scheduleProbe(now, target)
        changePending = false
        session = Session(profile, target, config.segmentDurationMs)
        phase = RecordingPhase.STARTING
        notice = RecordingNotice.WaitingForFrame
    }

    private fun storageFailure(target: RecordingTarget, publication: Boolean = false) {
        if (target.location == StorageLocation.USB) {
            StoragePathHelper.clearCache()
            val now = SystemClock.elapsedRealtime()
            if (publication) quarantine(target, now) else route.usbFailed(now)
            retry(RecordingNotice.UsbUnwritable, 0)
        } else retry(RecordingNotice.StorageUnavailable, RETRY_MS)
    }

    private fun encoderFailure(reason: EncoderFailureCause, fault: RecordingStage = RecordingStage.NONE) {
        val failed = encoders.removeFirst()
        ++encoderFailures
        AppLog.w(TAG, "Encoder failure #$encoderFailures $fault ${failed.codecName} hevc=${failed.hevc} dual=${failed.dual} ${failed.width}×${failed.height}")
        if (failed.dual) {
            history.rejectDual(failed)
        } else if (fault == RecordingStage.KEYFRAME) {
            history.preferDual(failed)
        } else if (reason == EncoderFailureCause.START_FAILED &&
            encoders.firstOrNull()?.let { it.dual && it.codecName == failed.codecName && it.hevc == failed.hevc } == true) {
            encoders.removeFirst()
        }
        val next = encoders.firstOrNull()
        val recovery = when {
            failed.dual && next != null && !next.dual && next.codecName == failed.codecName && next.hevc == failed.hevc ->
                EncoderRecovery.SINGLE
            encoders.isNotEmpty() -> EncoderRecovery.SWITCH
            else -> EncoderRecovery.EXHAUSTED
        }
        retry(RecordingNotice.EncoderFailure(reason, recovery), if (recovery == EncoderRecovery.EXHAUSTED) RETRY_MS else 0)
    }

    private fun retry(reason: RecordingNotice, delay: Long) {
        phase = if (delay == 0L) RecordingPhase.RECOVERING else RecordingPhase.FAILED
        retryAt = SystemClock.elapsedRealtime() + delay
        notice = reason
        AppLog.w(TAG, "Recording recovery: $reason, delay=$delay")
    }

    fun stop() {
        if (session != null) AppLog.i(TAG, "Recording stop requested")
        finish()
        notice = null
        phase = RecordingPhase.IDLE
        encoders.clear()
        encoderFailures = 0
        retryAt = 0
    }

    private fun finish(interruptedAt: RecordingStage = RecordingStage.NONE) {
        cancelProbe()
        val retiring = session ?: return
        retiring.confirmDestination()
        val target = retiring.current
        session = null
        finalizing = true
        released = lifetime.retire(control, native::stopRecording) { fault ->
            finalizing = false
            if (fault != RecordingStage.NONE) {
                if (fault == RecordingStage.PREVIOUS_DESTINATION) {
                    val previous = retiring.previous
                    AppLog.e(TAG, "Previous segment failed to publish: ${previous?.directory}")
                    if (previous != null) route.publicationFailed(previous, SystemClock.elapsedRealtime(), previous = true)
                } else {
                    AppLog.e(TAG, "Recording drain failed at $fault target=${target.location}")
                }
                if (fault == RecordingStage.PUBLISH && interruptedAt != fault && target.location == StorageLocation.USB) {
                    quarantine(target, SystemClock.elapsedRealtime())
                }
                if (phase == RecordingPhase.IDLE) notice = RecordingNotice.SaveFailed
            }
            wake()
        }
    }

    suspend fun awaitInputsReleased(onSlow: () -> Unit) { released?.awaitEncoderRelease(onSlow) }

    private inner class Session(
        val profile: EncodingProfile,
        var current: RecordingTarget,
        private var durationMs: Long,
    ) {
        val progress = RecordingProgress(SystemClock.elapsedRealtime(), profile.bitrates)
        var segment = 0
        var bitrate = profile.bitrate
        var preparedSegment = -1
        var destination = current
        private var queued = current
        var previous: RecordingTarget? = null
            private set
        private var requestedBitrate = profile.bitrate
        private var lastReportAt = progress.startedAt
        private var lastStats = RecordingMetrics(0, 0, 0, 0, 0, 0, profile.bitrate)
        private var nextReport = progress.startedAt + REPORT_INTERVAL_MS

        fun confirmDestination() {
            if (queued != current && native.usingDirectory(queued.directory)) {
                previous = current
                AppLog.i(TAG, "Recording destination switched: ${current.location}->${queued.location} (${queued.directory})")
                current = queued
            }
        }

        fun configureNext() {
            native.configureNext(destination.directory, durationMs, reserve)
            queued = destination
            changePending = false
        }

        fun update(config: RecordingConfig, stats: RecordingMetrics, slots: List<CameraSlot>, now: Long) {
            segment = stats.segmentIndex + 1
            bitrate = stats.bitrate
            val next = progress.targetBitrate
            if (next != requestedBitrate) {
                if (next != bitrate) {
                    AppLog.i(TAG, "Bitrate $bitrate -> $next lag=${progress.averageLagMs}ms drops=${progress.droppedPercent}%")
                    native.requestBitrate(next)
                }
                requestedBitrate = next
            }
            if (now >= nextReport) {
                reportWindow(stats, slots, now)
                nextReport = now + REPORT_INTERVAL_MS
            }
            if (!changePending && queued == destination) return
            durationMs = config.segmentDurationMs
            configureNext()
        }

        private fun reportWindow(stats: RecordingMetrics, slots: List<CameraSlot>, now: Long) {
            val elapsedMs = (now - lastReportAt).coerceAtLeast(1L)
            val dReq = (stats.requestedFrames - lastStats.requestedFrames).coerceAtLeast(0L)
            val dRen = (stats.renderedFrames - lastStats.renderedFrames).coerceAtLeast(0L)
            val dWr = (stats.writtenSamples - lastStats.writtenSamples).coerceAtLeast(0L)
            val dDrop = (stats.droppedFrames - lastStats.droppedFrames).coerceAtLeast(0L)
            val dGop = (stats.gopRejected - lastStats.gopRejected).coerceAtLeast(0L)
            val dLate = (stats.lateRejected - lastStats.lateRejected).coerceAtLeast(0L)
            val dBacklog = (stats.backlogRejected - lastStats.backlogRejected).coerceAtLeast(0L)
            val dBytes = (stats.bytesWritten - lastStats.bytesWritten).coerceAtLeast(0L)
            val dIoMs = (stats.ioUs - lastStats.ioUs).coerceAtLeast(0L) / 1_000L
            val dGopWaitMs = (stats.gopWaitUs - lastStats.gopWaitUs).coerceAtLeast(0L) / 1_000L
            val windowFps = dWr * 1000.0 / elapsedMs
            val actualKbps = dBytes * 8L / elapsedMs
            val targetKbps = stats.bitrate / 1000
            val cameras = slots.joinToString(" ") { slot ->
                if (slot.live) "${slot.spec.name}:${String.format(Locale.US, "%.1f", slot.fps)}"
                else "${slot.spec.name}:off"
            }
            val message = String.format(
                Locale.US,
                "perf %s dual=%b %s seg=#%d fps=%.1f kbps=%d/%d req=%d ren=%d wr=%d drop=%d(gop=%d,late=%d,backlog=%d) io=%dms sync=%dms rot=%dms gopWait=%dms cams=[%s]",
                profile.codecName,
                profile.dual,
                current.location,
                stats.segmentIndex + 1,
                windowFps,
                actualKbps,
                targetKbps,
                dReq,
                dRen,
                dWr,
                dDrop,
                dGop,
                dLate,
                dBacklog,
                dIoMs,
                stats.syncUs / 1_000L,
                stats.rotationUs / 1_000L,
                dGopWaitMs,
                cameras,
            )
            val degraded = (dReq > 0 && dDrop * 20 >= dReq) ||
                dIoMs * 5 >= elapsedMs ||
                stats.syncUs >= 150_000L ||
                stats.rotationUs >= 500_000L
            if (degraded) AppLog.w(TAG, message) else AppLog.i(TAG, message)
            lastReportAt = now
            lastStats = stats
        }
    }

    private companion object {
        const val TAG = "CameraRecording"
        const val RETRY_MS = 5_000L
        const val PROBE_MS = 5_000L
        const val REPORT_INTERVAL_MS = 30_000L
        val lifetime = RecordingLifetime(PlaybackCacheMaintainer::setRecordingActive)
        val history = EncoderHistory()
    }
}
