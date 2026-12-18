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
    private val dropHistory = arrayOfNulls<RecordingMetrics>(4)
    private var nextWindow = 0
    private var busyWindows = 0
    private var clearWindows = 0
    private var increaseAfter = startedAt
    private var unconfirmedSince: Long? = null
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

    val nextDeadlineMs: Long get() = minOf(
        sampledAt + SAMPLE_MS,
        writtenAt + if (phase == RecordingPhase.RECOVERING) STALL_MS else SILENCE_MS,
    )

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
            silence >= SILENCE_MS -> RecordingPhase.RECOVERING
            written == 0L -> RecordingPhase.STARTING
            else -> RecordingPhase.RECORDING
        }
        if (silence >= STALL_MS) return when {
            metrics.muxStage.storage -> metrics.muxStage
            metrics.muxStage == RecordingStage.KEYFRAME -> RecordingStage.KEYFRAME
            now - requestedAt >= STALL_MS -> RecordingStage.CAPTURE
            metrics.renderedFrames <= metrics.dequeuedSamples -> RecordingStage.PRESENT
            else -> RecordingStage.CODEC
        }
        if (newFrames && metrics.writeLagMs >= 0) {
            lagSum += metrics.writeLagMs
            lagSamples++
        }
        val elapsed = now - sampledAt
        if (elapsed < SAMPLE_MS) return RecordingStage.NONE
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
        adjustBitrate(metrics, dropped, saved, now)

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

    private companion object {
        const val SAMPLE_MS = 1_000L
        const val SILENCE_MS = 2_000L
        const val STALL_MS = 5_000L
    }

    private fun resetLoad() {
        dropHistory.fill(null)
        busyWindows = 0
        clearWindows = 0
    }

    private fun sustainedDrops(metrics: RecordingMetrics, dropped: Long): Boolean {
        // 存各窗口起点，按四窗总帧数计算丢帧率，避免低帧率时单帧损失被放大。
        dropHistory[nextWindow] = sample
        nextWindow = (nextWindow + 1) % dropHistory.size
        val start = dropHistory[nextWindow] ?: return false
        val losses = metrics.droppedFrames - start.droppedFrames
        // 当前和此前都要有损失，不能让一次尖峰在后续健康窗口触发降档。
        return dropped > 0 && losses > dropped && losses >= 4 &&
            losses * 20 >= metrics.requestedFrames - start.requestedFrames
    }

    private fun adjustBitrate(metrics: RecordingMetrics, dropped: Long, saved: Long, now: Long) {
        val applied = metrics.bitrate
        // Native retries transient failures. After a sustained refusal, rebase on the
        // confirmed rate and require fresh pressure before asking the driver again.
        if (applied != targetBitrate) {
            resetLoad()
            val since = unconfirmedSince ?: now.also { unconfirmedSince = it }
            if (now - since >= 30_000L) {
                targetBitrate = applied.coerceIn(bitrates)
                unconfirmedSince = null
            }
            return
        }
        unconfirmedSince = null
        // 冷却从实际生效算起，只限制上调；断流不能作为负载或恢复的证据。
        if (applied != sample.bitrate) increaseAfter = now + 30_000L
        if (averageLagMs < 0) {
            resetLoad()
            return
        }

        val sustained = sustainedDrops(metrics, dropped)
        val busy = averageLagMs >= 150 || (dropped >= 2 && droppedPercent >= 10.0)
        val clear = saved > 0 && averageLagMs <= 70 && droppedPercent <= 1.0
        busyWindows = if (busy) busyWindows + 1 else 0
        clearWindows = if (clear) clearWindows + 1 else 0
        if (busyWindows >= 2 || sustained) {
            targetBitrate = (applied * 4 / 5).coerceAtLeast(bitrates.first)
        } else if (clearWindows >= 15 && now >= increaseAfter) {
            targetBitrate = (applied + bitrates.last / 10).coerceAtMost(bitrates.last)
        }
        if (targetBitrate != applied) resetLoad()
    }
}
