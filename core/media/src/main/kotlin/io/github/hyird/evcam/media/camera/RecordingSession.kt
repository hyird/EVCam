package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.media.jni.NativeCompositor
import io.github.hyird.evcam.media.jni.NativeMetricsSnapshot
import io.github.hyird.evcam.media.recording.EncodingProfile
import io.github.hyird.evcam.media.recording.RecordingMetrics
import io.github.hyird.evcam.media.recording.RecordingProgress
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.storage.StoragePathHelper.RecordingTarget

/** Only this session can address its native writer. Once detached, it is observation-only. */
internal class RecordingSession(
    val profile: EncodingProfile,
    target: RecordingTarget,
    private val native: NativeCompositor,
    startedAt: Long,
    private var durationMs: Long,
    private var reserved: Long,
) {
    val progress = RecordingProgress(startedAt, profile.bitrates)
    val destinations = SegmentDestinations(target)
    val current get() = destinations.current
    var destination = target
    var segment = 0
        private set
    var bitrate = profile.bitrate
        private set
    var preparedSegment = -1
    private var requestedBitrate = profile.bitrate
    private val diagnostics = RecordingDiagnostics(startedAt, profile)

    fun confirmDestination(metrics: NativeMetricsSnapshot) {
        val previous = destinations.active
        destinations.observe(metrics.destinationId, metrics.attemptId)
        if (destinations.active != previous) {
            AppLog.i("CameraRecording", "First sample on ${current.location}: ${current.directory}")
        }
    }

    fun configureNext(duration: Long, reserve: Long) {
        if (duration == durationMs && reserve == reserved && destinations.queued == destination) return
        durationMs = duration
        reserved = reserve
        native.configureNext(destination.directory, duration, reserve, destinations.queue(destination))
    }

    fun withdrawSwitch() {
        destination = current
        configureNext(durationMs, reserved)
    }

    fun update(stats: RecordingMetrics, slots: List<CameraSlot>, now: Long) {
        segment = if (stats.writtenSamples == 0L) 0 else stats.segmentIndex + 1
        bitrate = stats.bitrate
        val next = progress.targetBitrate
        if (next != requestedBitrate) {
            if (next != bitrate) {
                AppLog.i("CameraRecording", "Bitrate $bitrate -> $next lag=${progress.averageLagMs}ms drops=${progress.droppedPercent}%")
                native.requestBitrate(next)
            }
            requestedBitrate = next
        }
        diagnostics.report(stats, slots, current, now)
    }
}
