package io.github.hyird.evcam.media.recording

import io.github.hyird.evcam.domain.camera.RecordingPhase

/** One writer generation. Submitted or dequeued samples are not successful writes. */
internal class RecordingProgress(val startedAt: Long, private val bitrates: IntRange) {
    private var sampledAt = startedAt
    private var sample = RecordingMetrics(0, 0, 0, 0, 0, 0, 0)
    private var writtenAt = startedAt
    private var written = 0L
    private var requestedAt = startedAt
    private var requested = 0L
    private var overloadedSince: Long? = null
    private var lagSum = 0L
    private var lagSamples = 0
    private var busyWindows = 0
    private var clearWindows = 0
    var targetBitrate = bitrates.last
        private set
    var averageLagMs = -1L
        private set
    var fps = 0.0
        private set
    var droppedPercent = 0.0
        private set
    var bytesPerSecond = 0.0
        private set
    var phase = RecordingPhase.STARTING
        private set
    val overloaded get() = overloadedSince?.let { sampledAt - it >= 5_000L } == true

    /** NONE means keep the current generation. A timeout identifies the blocked stage, not a codec verdict. */
    fun update(now: Long, metrics: RecordingMetrics): RecordingStage {
        val newFrames = metrics.requestedFrames > requested
        if (newFrames) {
            requestedAt = now
            requested = metrics.requestedFrames
        }
        if (metrics.writtenSamples > written && metrics.bytesWritten > 0L) {
            writtenAt = now
            written = metrics.writtenSamples
        }
        val silence = now - writtenAt
        phase = when {
            silence >= 2_000L -> RecordingPhase.RECOVERING
            written == 0L -> RecordingPhase.STARTING
            else -> RecordingPhase.RECORDING
        }
        if (silence >= 5_000L) return when {
            metrics.muxStage.storage -> metrics.muxStage
            metrics.muxStage == RecordingStage.KEYFRAME -> RecordingStage.KEYFRAME
            now - requestedAt >= 5_000L -> RecordingStage.CAPTURE
            metrics.renderedFrames <= metrics.dequeuedSamples -> RecordingStage.PRESENT
            else -> RecordingStage.CODEC
        }
        if (newFrames && metrics.writeLagMs >= 0) {
            lagSum += metrics.writeLagMs
            lagSamples++
        }
        val elapsed = now - sampledAt
        if (elapsed < 1_000L) return RecordingStage.NONE
        val arrivals = metrics.requestedFrames - sample.requestedFrames
        val dropped = metrics.droppedFrames - sample.droppedFrames
        val saved = metrics.writtenSamples - sample.writtenSamples
        val bytes = metrics.bytesWritten - sample.bytesWritten
        fps = saved * 1000.0 / elapsed
        bytesPerSecond = bytes * 1000.0 / elapsed
        droppedPercent = if (arrivals > 0) dropped * 100.0 / arrivals else 0.0
        averageLagMs = if (lagSamples > 0) lagSum / lagSamples else -1
        lagSum = 0
        lagSamples = 0
        adjustBitrate(metrics.bitrate, saved)

        // Only sustained codec-side rejection is evidence against dual mode.
        // Exclude startup, rotation, storage pressure and drops upstream of the codec.
        val gop = metrics.gopRejected - sample.gopRejected + metrics.lateRejected - sample.lateRejected
        val backlog = metrics.backlogRejected - sample.backlogRejected
        val congested = phase == RecordingPhase.RECORDING && sample.writtenSamples > 0 &&
            metrics.segmentIndex == sample.segmentIndex && !metrics.muxStage.storage &&
            metrics.ioUs - sample.ioUs < elapsed * 200 && arrivals >= 10 &&
            saved * 10 < arrivals * 9 && dropped * 10 >= arrivals && (gop + backlog) * 10 >= arrivals
        overloadedSince = if (congested) overloadedSince ?: sampledAt else null
        sampledAt = now
        sample = metrics
        return RecordingStage.NONE
    }

    private fun adjustBitrate(applied: Int, encoded: Long) {
        // Wait for the writer to accept the previous target. Ignore gaps in camera input.
        val valid = averageLagMs >= 0 && applied == targetBitrate
        val busy = valid && (averageLagMs >= 150 || droppedPercent >= 5.0)
        val clear = valid && encoded > 0 && averageLagMs <= 70 && droppedPercent <= 1.0
        busyWindows = if (busy) busyWindows + 1 else 0
        clearWindows = if (clear) clearWindows + 1 else 0
        // React to sustained pressure faster than recovery, ignoring short flush and GOP spikes.
        if (busyWindows >= 2) {
            targetBitrate = (applied * 4 / 5).coerceAtLeast(bitrates.first)
            busyWindows = 0
        } else if (clearWindows >= 5) {
            targetBitrate = (applied + bitrates.last / 10).coerceAtMost(bitrates.last)
            clearWindows = 0
        }
    }
}
