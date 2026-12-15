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
            finish()
            retry(RecordingNotice.UsbRemoved, 0)
        } else if (route.affected(ejectedRoot, active.destination)) {
            // Withdraw a previously queued switch immediately, before the next sync sample.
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
            finish()
            when {
                fault.storage -> storageFailure(current.current)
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
        current.update(config, stats, now)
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
        val reserved = reserve
        probe = control.async {
            if (encoders.isEmpty()) {
                val profiles = withContext(Dispatchers.IO) {
                    EncodingProfiles(config.size.width, config.size.height, fps, config.codec).discover()
                }
                encoders = history.filter(profiles)
            }
            val profile = encoders.firstOrNull() ?: return@async null
            StoragePreparation.prepare(context, location, checked, plan?.bitrate ?: profile.bitrate,
                config.segmentDurationMs, reserved, plan, segments.latest)
        }.also { job -> job.invokeOnCompletion { if (it == null) wake() } }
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
                finish()
                storageFailure(current.current)
                return false
            } else {
                // A failed prediction must not truncate a valid segment. An unavailable
                // alternative USB volume can be deferred without leaving internal storage.
                current.destination = if (!result.ready && result.target.location == StorageLocation.USB &&
                    current.current.location != StorageLocation.USB) {
                    route.usbFailed(now)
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
            retry(RecordingNotice.UnsupportedEncoder(config.size.width, config.size.height), RETRY_MS)
            return
        }
        val target = prepared.target
        if (!prepared.ready) {
            storageFailure(target)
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
                fault.storage -> storageFailure(target)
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

    private fun storageFailure(target: RecordingTarget) {
        if (target.location == StorageLocation.USB) {
            StoragePathHelper.clearCache()
            route.usbFailed(SystemClock.elapsedRealtime())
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
        finish()
        notice = null
        phase = RecordingPhase.IDLE
        encoders.clear()
        encoderFailures = 0
        retryAt = 0
    }

    private fun finish() {
        cancelProbe()
        if (session == null) return
        session = null
        finalizing = true
        released = lifetime.retire(control, native::stopRecording) { fault ->
            finalizing = false
            if (fault != RecordingStage.NONE) {
                AppLog.e(TAG, "Recording drain failed at $fault")
                if (phase == RecordingPhase.IDLE) notice = RecordingNotice.SaveFailed
            }
            wake()
        }
    }

    suspend fun awaitInputsReleased() { released?.await() }

    private inner class Session(
        val profile: EncodingProfile,
        var current: RecordingTarget,
        private var durationMs: Long,
    ) {
        val progress = RecordingProgress(SystemClock.elapsedRealtime())
        var segment = 0
        var bitrate = profile.bitrate
        var preparedSegment = -1
        var destination = current
        private var queued = current
        private var requestedBitrate = profile.bitrate
        private var nextRequest = 0L
        private var nextReport = progress.startedAt + 10_000L

        fun confirmDestination() {
            if (queued != current && native.usingDirectory(queued.directory)) current = queued
        }

        fun configureNext() {
            native.configureNext(destination.directory, durationMs, reserve)
            queued = destination
            changePending = false
        }

        fun update(config: RecordingConfig, stats: RecordingMetrics, now: Long) {
            segment = stats.segmentIndex + 1
            bitrate = stats.bitrate
            val next = profile.adjustedBitrate(bitrate, progress.fps)
            if (next != bitrate && (next != requestedBitrate || now >= nextRequest)) {
                native.requestBitrate(next)
                requestedBitrate = next
                nextRequest = now + RETRY_MS
            }
            if (now >= nextReport) {
                AppLog.d(TAG, "${profile.codecName} dual=${profile.dual} ${current.location} fps=${progress.fps} $stats")
                nextReport = now + 10_000L
            }
            if (!changePending && queued == destination) return
            durationMs = config.segmentDurationMs
            configureNext()
        }
    }

    private companion object {
        const val TAG = "CameraRecording"
        const val RETRY_MS = 5_000L
        const val PROBE_MS = 5_000L
        val lifetime = RecordingLifetime(PlaybackCacheMaintainer::setRecordingActive)
        val history = EncoderHistory()
    }
}
