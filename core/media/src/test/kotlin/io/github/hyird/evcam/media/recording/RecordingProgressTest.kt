package io.github.hyird.evcam.media.recording

import io.github.hyird.evcam.domain.camera.RecordingPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingProgressTest {
    @Test fun submittedFramesAreNotWritesAndStalledProgressIsNotRecording() {
        val progress = RecordingProgress(500)
        val submitted = RecordingMetrics(30, 30, 0, 0, 0, 0, 900_000)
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
        val submitted = RecordingMetrics(120, 30, 0, 90, 0, 0, 2_000_000)
        for (stage in listOf(RecordingStage.PREPARE, RecordingStage.WRITE, RecordingStage.INDEX,
            RecordingStage.SYNC, RecordingStage.PUBLISH, RecordingStage.KEYFRAME)) {
            val progress = RecordingProgress(0)
            val blocked = submitted.copy(muxStage = stage, dequeuedSamples = 28)
            assertEquals(RecordingStage.NONE, progress.update(2_000, blocked))
            assertEquals(RecordingPhase.RECOVERING, progress.phase)
            assertEquals(RecordingStage.NONE, progress.update(4_999, blocked.copy(requestedFrames = 121)))
            assertEquals(stage, progress.update(5_000, blocked.copy(requestedFrames = 122)))
        }
        assertEquals(RecordingStage.CODEC, RecordingProgress(0).update(5_000, submitted))
        assertEquals(RecordingStage.PRESENT, RecordingProgress(0).update(5_000, submitted.copy(renderedFrames = 0)))
    }

    @Test fun onlySustainedEncoderRejectionTriggersFallbackNotDiskOrGpuPressure() {
        fun sample(s: Long) = RecordingMetrics(30 * s, 18 * s, 18 * s, 12 * s, 0, 110_000 * s, 2_000_000,
            gopRejected = 6 * s, lateRejected = s, backlogRejected = 5 * s, ioUs = 5_000 * s)
        val dual = RecordingProgress(0)
        val slowDisk = RecordingProgress(0)
        val upstream = RecordingProgress(0)
        val rotating = RecordingProgress(0)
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
        val moderate = RecordingProgress(0)
        for (s in 1L..6L) {
            moderate.update(1_000 * s, RecordingMetrics(30 * s, 26 * s, 26 * s, 4 * s, 0, 150_000 * s,
                2_000_000, gopRejected = 2 * s, backlogRejected = 2 * s, ioUs = 4_000 * s))
            if (s < 6) assertFalse(moderate.overloaded)
        }
        assertTrue(moderate.overloaded)
    }

    @Test fun sustainedOverloadAdjustsBitrateWithoutRestartingOrChangingSize() {
        val encoders = EncodingProfiles(1920, 1440, 60)
        encoders.add("device", false, true, 1..50_000_000) { _, _ -> 1..60 }
        val profile = encoders.ranked().single()
        val progress = RecordingProgress(0)
        var target = profile.bitrate
        for (s in 1L..10L) {
            val stats = RecordingMetrics(60 * s, 10 * s, 10 * s, 50 * s, 0, 100_000 * s, target)
            assertEquals(RecordingStage.NONE, progress.update(1000 * s, stats))
            assertEquals(RecordingPhase.RECORDING, progress.phase)
            target = profile.adjustedBitrate(target, progress.fps)
            assertEquals(6_000_000, target)
        }
        val recovered = RecordingMetrics(660, 160, 160, 500, 1, 3_000_000, target)
        assertEquals(RecordingStage.NONE, progress.update(11_000, recovered))
        assertEquals(24_000_000, profile.adjustedBitrate(target, progress.fps))
    }
}
