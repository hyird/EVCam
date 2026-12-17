package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.media.recording.EncodingProfile
import io.github.hyird.evcam.media.recording.RecordingMetrics
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.storage.StoragePathHelper.RecordingTarget
import java.util.Locale

internal class RecordingDiagnostics(private var sampledAt: Long, private val profile: EncodingProfile) {
    private var last = RecordingMetrics(0, 0, 0, 0, 0, 0, profile.bitrate)

    fun report(stats: RecordingMetrics, slots: List<CameraSlot>, current: RecordingTarget, now: Long) {
        val elapsed = now - sampledAt
        if (elapsed < 30_000L) return
        val requests = stats.requestedFrames - last.requestedFrames
        val drops = stats.droppedFrames - last.droppedFrames
        val samples = stats.writtenSamples - last.writtenSamples
        val ioMs = (stats.ioUs - last.ioUs) / 1_000L
        val cameras = slots.joinToString(" ") { slot ->
            if (slot.live) "${slot.spec.name}:${String.format(Locale.US, "%.1f", slot.fps)}" else "${slot.spec.name}:off"
        }
        val message = String.format(
            Locale.US,
            "perf %s dual=%b %s seg=#%d fps=%.1f kbps=%d/%d req=%d ren=%d wr=%d drop=%d(gop=%d,late=%d,backlog=%d,isp=%d) io=%dms sync=%dms rot=%dms gopWait=%dms cams=[%s]",
            profile.codecName, profile.dual, current.location, stats.segmentIndex + 1, samples * 1000.0 / elapsed,
            (stats.bytesWritten - last.bytesWritten) * 8 / elapsed, stats.bitrate / 1000, requests,
            stats.renderedFrames - last.renderedFrames, samples, drops, stats.gopRejected - last.gopRejected,
            stats.lateRejected - last.lateRejected, stats.backlogRejected - last.backlogRejected,
            stats.ispRejected - last.ispRejected, ioMs, stats.syncUs / 1000, stats.rotationUs / 1000,
            (stats.gopWaitUs - last.gopWaitUs) / 1000, cameras,
        )
        val degraded = (requests > 0 && drops * 20 >= requests) || ioMs * 5 >= elapsed ||
            stats.syncUs >= 150_000L || stats.rotationUs >= 500_000L
        if (degraded) AppLog.w("CameraRecording", message) else AppLog.i("CameraRecording", message)
        sampledAt = now
        last = stats
    }
}
