package io.github.hyird.evcam.media.recording

import io.github.hyird.evcam.domain.camera.RecordingPhase

/** One writer generation. Never infer success from a codec handle, a submitted frame or a header. */
internal class RecordingProgress(val startedAt: Long) {
    private var sampledAt = startedAt
    private var sample = RecordingMetrics(0, 0, 0, 0, 0, 0, 0)
    private var writtenAt = startedAt
    private var written = 0L
    var fps = 0.0
        private set
    var droppedPercent = 0.0
        private set
    var bytesPerSecond = 0.0
        private set
    var phase = RecordingPhase.STARTING
        private set

    enum class Action { KEEP, RESTART }

    fun update(now: Long, metrics: RecordingMetrics): Action {
        if (metrics.encodedSamples > written && metrics.bytesWritten > 0L) {
            writtenAt = now
            written = metrics.encodedSamples
        }
        val silence = now - writtenAt
        phase = when {
            silence >= 2_000L -> RecordingPhase.RECOVERING
            written == 0L -> RecordingPhase.STARTING
            else -> RecordingPhase.RECORDING
        }
        if (silence >= 5_000L) return Action.RESTART
        val elapsed = now - sampledAt
        if (elapsed < 1_000L) return Action.KEEP
        val requested = metrics.requestedFrames - sample.requestedFrames
        val dropped = metrics.droppedFrames - sample.droppedFrames
        val encoded = metrics.encodedSamples - sample.encodedSamples
        val bytes = metrics.bytesWritten - sample.bytesWritten
        fps = encoded * 1000.0 / elapsed
        bytesPerSecond = bytes * 1000.0 / elapsed
        droppedPercent = if (requested > 0) dropped * 100.0 / requested else 0.0
        sampledAt = now
        sample = metrics
        return Action.KEEP
    }
}
