package io.github.hyird.evcam.domain.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingBitrateTest {
    @Test fun legacyStandardBudgetScalesEachOfFourCamerasBeforeCombining() {
        val budget = RecordingBitrate(1920, 1536)
        assertEquals(12_800_000, budget.singleCamera)
        assertEquals(51_200_000, budget.maximum)
        assertEquals(budget.maximum, RecordingBitrate(1536, 1920).maximum)
        assertEquals(36_000_000, RecordingBitrate(1920, 1080).maximum)
        assertEquals(16_000_000, RecordingBitrate(640, 360).maximum)
        assertEquals(16_000_000, RecordingBitrate(1280, 720).maximum)
        assertEquals(80_000_000, RecordingBitrate(3840, 2160).maximum)
        assertEquals(80_000_000, RecordingBitrate(Int.MAX_VALUE, Int.MAX_VALUE).maximum)
    }

    @Test fun onlyTheIntersectionWithHardwareLimitsMayBeUsed() {
        val budget = RecordingBitrate(1920, 1536)
        assertEquals(16_000_000..50_000_000, budget.supportedRange(10_000..50_000_000))
        assertEquals(18_000_000..51_200_000, budget.supportedRange(18_000_000..60_000_000))
        assertTrue(budget.supportedRange(1..15_999_999).isEmpty())
        assertTrue(budget.supportedRange(52_000_000..60_000_000).isEmpty())
    }
}
