package io.github.hyird.evcam.media.recording

import io.github.hyird.evcam.domain.camera.RecordingPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingProgressTest {
    @Test fun submittedFramesAreNotWritesAndStalledProgressIsNotRecording() {
        val progress = RecordingProgress(500, 16_000_000..50_000_000)
        val submitted = RecordingMetrics(30, 30, 0, 0, 0, 0, 50_000_000)
        assertEquals(RecordingStage.NONE, progress.update(800, submitted))
        assertEquals(RecordingPhase.STARTING, progress.phase)
        progress.update(900, submitted.copy(writtenSamples = 1, dequeuedSamples = 1))
        assertEquals(RecordingPhase.STARTING, progress.phase)
        val written = submitted.copy(writtenSamples = 24, dequeuedSamples = 24, droppedFrames = 6, bytesWritten = 120_000)
        progress.update(1_500, written)
        assertEquals(RecordingPhase.RECORDING, progress.phase)
        assertEquals(24.0, progress.fps, 0.001)
        assertEquals(20.0, progress.droppedPercent, 0.001)
        assertEquals(120_000.0, progress.bytesPerSecond, 0.001)
        assertEquals(RecordingStage.NONE, progress.update(3_500, written))
        assertEquals(RecordingPhase.RECOVERING, progress.phase)
        val resumed = written.copy(writtenSamples = 25, dequeuedSamples = 25, bytesWritten = 125_000)
        progress.update(3_850, resumed)
        assertEquals(RecordingPhase.RECORDING, progress.phase)
        assertEquals(RecordingStage.CAPTURE, progress.update(8_850, resumed))
        assertEquals(RecordingPhase.RECOVERING, progress.phase)
    }

    @Test fun storageAndKeyframeWaitsDoNotMasqueradeAsCodecQueueStalls() {
        val range = 16_000_000..50_000_000
        val submitted = RecordingMetrics(120, 30, 0, 90, 0, 0, 50_000_000)
        for (stage in listOf(RecordingStage.PREPARE, RecordingStage.WRITE, RecordingStage.INDEX,
            RecordingStage.SYNC, RecordingStage.PUBLISH, RecordingStage.KEYFRAME)) {
            val progress = RecordingProgress(0, range)
            val blocked = submitted.copy(muxStage = stage, dequeuedSamples = 28)
            assertEquals(RecordingStage.NONE, progress.update(2_000, blocked))
            assertEquals(RecordingPhase.RECOVERING, progress.phase)
            assertEquals(RecordingStage.NONE, progress.update(4_999, blocked.copy(requestedFrames = 121)))
            assertEquals(stage, progress.update(5_000, blocked.copy(requestedFrames = 122)))
        }
        assertEquals(RecordingStage.CODEC, RecordingProgress(0, range).update(5_000, submitted))
        assertEquals(RecordingStage.PRESENT, RecordingProgress(0, range).update(5_000, submitted.copy(renderedFrames = 0)))
    }

    @Test fun onlySustainedEncoderRejectionTriggersFallbackNotDiskOrGpuPressure() {
        val range = 16_000_000..50_000_000
        fun sample(s: Long) = RecordingMetrics(30 * s, 18 * s, 18 * s, 12 * s, 0, 110_000 * s, 50_000_000,
            gopRejected = 6 * s, lateRejected = s, backlogRejected = 5 * s, ioUs = 5_000 * s)
        val dual = RecordingProgress(0, range)
        val slowDisk = RecordingProgress(0, range)
        val upstream = RecordingProgress(0, range)
        val rotating = RecordingProgress(0, range)
        for (s in 1L..6L) {
            val stats = sample(s)
            dual.update(1_000 * s, stats)
            slowDisk.update(1_000 * s, stats.copy(ioUs = s * 400_000))
            upstream.update(1_000 * s, stats.copy(gopRejected = 0, lateRejected = 0, backlogRejected = 0))
            rotating.update(1_000 * s, stats.copy(segmentIndex = (s / 3).toInt()))
            if (s < 6) assertFalse(dual.overloaded)
        }
        assertTrue(dual.overloaded)
        assertFalse(slowDisk.overloaded)
        assertFalse(upstream.overloaded)
        assertFalse(rotating.overloaded)
        dual.update(7_000, sample(6).copy(requestedFrames = 210, renderedFrames = 138, writtenSamples = 138,
            dequeuedSamples = 138, bytesWritten = 800_000))
        assertFalse(dual.overloaded)

        // Moderate 13% sustained codec-side rejection (4 drops/30 fps) also triggers dual fallback.
        val moderate = RecordingProgress(0, range)
        for (s in 1L..6L) {
            moderate.update(1_000 * s, RecordingMetrics(30 * s, 26 * s, 26 * s, 4 * s, 0, 150_000 * s,
                50_000_000, gopRejected = 2 * s, backlogRejected = 2 * s, ioUs = 4_000 * s))
            if (s < 6) assertFalse(moderate.overloaded)
        }
        assertTrue(moderate.overloaded)
    }

    private class Writer(range: IntRange = 16_000_000..50_000_000) {
        val progress = RecordingProgress(0, range)
        private var now = 0L
        private var frames = 0L
        private var dropped = 0L

        fun tick(lag: Long, count: Int = 30, lost: Int = 0, ms: Long = 1000, applied: Int = progress.targetBitrate): Int {
            now += ms
            frames += count
            dropped += lost
            val written = frames - dropped
            val stats = RecordingMetrics(frames, written, written, dropped, 0, written * 100_000, applied, writeLagMs = lag)
            assertEquals(RecordingStage.NONE, progress.update(now, stats))
            return progress.targetBitrate
        }
    }

    @Test fun sustainedWriteLagLowersTargetEvenAtFullFpsAndRecoversGradually() {
        val writer = Writer()
        assertEquals(50_000_000, writer.tick(200))
        assertEquals(40_000_000, writer.tick(200))
        assertEquals(30.0, writer.progress.fps, 0.001)
        repeat(20) { writer.tick(200) }
        assertEquals(16_000_000, writer.progress.targetBitrate)
        repeat(4) { assertEquals(16_000_000, writer.tick(30)) }
        assertEquals(21_000_000, writer.tick(30))
        repeat(40) { writer.tick(30) }
        assertEquals(50_000_000, writer.progress.targetBitrate)
    }

    @Test fun dropsAlsoReduceTargetButUnconfirmedChangesAreNotCompounded() {
        val writer = Writer()
        repeat(2) { writer.tick(10, lost = 3) }
        assertEquals(40_000_000, writer.progress.targetBitrate)
        repeat(6) { assertEquals(40_000_000, writer.tick(250, applied = 50_000_000)) }
        repeat(2) { writer.tick(10, lost = 3) }
        assertEquals(32_000_000, writer.progress.targetBitrate)
    }

    @Test fun lowInputRateIsNotOverloadAndIdleTimeDoesNotCountAsRecovery() {
        val writer = Writer()
        repeat(6) { assertEquals(50_000_000, writer.tick(0, count = 5)) }
        writer.tick(200)
        writer.tick(250, count = 0)
        assertEquals(50_000_000, writer.tick(200))
        assertEquals(40_000_000, writer.tick(200))
        repeat(4) { writer.tick(30) }
        writer.tick(0, count = 0)
        assertEquals(40_000_000, writer.tick(30))
    }

    @Test fun usesWholeWindowsAndIgnoresIsolatedSpikesAndModeratePressure() {
        val writer = Writer()
        repeat(4) {
            repeat(3) { writer.tick(30, count = 7, ms = 250) }
            assertEquals(50_000_000, writer.tick(300, count = 9, ms = 250))
        }
        repeat(7) { assertEquals(50_000_000, writer.tick(250, count = 7, ms = 250)) }
        assertEquals(40_000_000, writer.tick(250, count = 7, ms = 250))
        repeat(10) { assertEquals(40_000_000, writer.tick(100)) }
    }

    @Test fun honorsHigherHardwareMinimumAndFixedRateRange() {
        for (min in listOf(25_000_000, 50_000_000)) {
            val writer = Writer(min..50_000_000)
            repeat(20) { writer.tick(300) }
            assertEquals(min, writer.progress.targetBitrate)
        }
    }
}
