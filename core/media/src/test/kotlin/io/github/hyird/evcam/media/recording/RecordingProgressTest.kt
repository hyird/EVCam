package io.github.hyird.evcam.media.recording

import io.github.hyird.evcam.domain.camera.RecordingPhase
import io.github.hyird.evcam.media.recording.RecordingProgress.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingProgressTest {
    @Test fun submittedFramesAreNotWritesAndStalledProgressIsNotRecording() {
        val progress = RecordingProgress(500)
        val submitted = RecordingMetrics(30, 30, 0, 0, 0, 0, 900_000)
        assertEquals(Action.KEEP, progress.update(800, submitted))
        assertEquals(RecordingPhase.STARTING, progress.phase)
        progress.update(900, submitted.copy(encodedSamples = 1))
        assertEquals(RecordingPhase.STARTING, progress.phase)
        val written = submitted.copy(encodedSamples = 24, droppedFrames = 6, bytesWritten = 120_000)
        progress.update(1_500, written)
        assertEquals(RecordingPhase.RECORDING, progress.phase)
        assertEquals(24.0, progress.fps, 0.001)
        assertEquals(20.0, progress.droppedPercent, 0.001)
        assertEquals(120_000.0, progress.bytesPerSecond, 0.001)
        assertEquals(Action.KEEP, progress.update(3_500, written))
        assertEquals(RecordingPhase.RECOVERING, progress.phase)
        val resumed = written.copy(encodedSamples = 25, bytesWritten = 125_000)
        progress.update(3_850, resumed)
        assertEquals(RecordingPhase.RECORDING, progress.phase)
        assertEquals(Action.RESTART, progress.update(8_850, resumed))
        assertEquals(RecordingPhase.RECOVERING, progress.phase)
    }

    @Test fun sustainedOverloadAdjustsBitrateWithoutRestartingOrChangingSize() {
        val encoders = EncodingProfiles(1920, 1440, 60)
        encoders.add("device", false, true, 1..50_000_000) { _, _ -> 1..60 }
        val profile = encoders.ranked().single()
        val progress = RecordingProgress(0)
        var target = profile.bitrate
        for (s in 1L..10L) {
            val stats = RecordingMetrics(60 * s, 10 * s, 10 * s, 50 * s, 0, 100_000 * s, target)
            assertEquals(Action.KEEP, progress.update(1000 * s, stats))
            assertEquals(RecordingPhase.RECORDING, progress.phase)
            target = profile.adjustedBitrate(target, progress.fps)
            assertEquals(6_000_000, target)
        }
        val recovered = RecordingMetrics(660, 160, 160, 500, 1, 3_000_000, target)
        assertEquals(Action.KEEP, progress.update(11_000, recovered))
        assertEquals(24_000_000, profile.adjustedBitrate(target, progress.fps))
    }
}
