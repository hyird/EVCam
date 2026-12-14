package io.github.hyird.evcam.domain.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingBitrateTest {
    @Test fun oneMosaicIsBudgetedFromPixelsAndActualFrames() {
        val avc = RecordingBitrate(1920, 1440, false)
        assertEquals(12_000_000, avc.target(30.0))
        assertEquals(10_000_000, avc.target(25.0))
        assertEquals(24_000_000, avc.target(60.0))
        assertEquals(3_000_000, RecordingBitrate(960, 720, false).target(30.0))
        assertEquals(avc.target(29.5), RecordingBitrate(1440, 1920, false).target(29.5))
    }

    @Test fun slowAndSmallInputsKeepTheCodecSpecificFloor() {
        for (hevc in listOf(false, true)) {
            val base = if (hevc) 1_400_000 else 2_000_000
            assertEquals(base, RecordingBitrate(640, 360, hevc).target(1.0))
            assertEquals(base, RecordingBitrate(1280, 720, hevc).minimum)
            val large = RecordingBitrate(1920, 1440, hevc)
            assertEquals(3 * base, large.minimum)
            assertEquals(large.minimum, large.target(2.5))
            assertEquals(large.minimum, large.target(15.0))
            assertEquals(large.minimum * 2, large.target(30.0))
        }
    }
}
