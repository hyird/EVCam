package io.github.hyird.evcam.domain.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingBitrateTest {
    @Test fun compositeBudgetScalesMinAndMaxByResolutionAndCapsAt32Mbps() {
        val cases = listOf(
            Triple(320, 240, 1_000_000..4_000_000),
            Triple(640, 360, 1_500_000..6_000_000),
            Triple(1280, 720, 3_000_000..12_000_000),
            Triple(1920, 1080, 4_500_000..18_000_000),
            Triple(1920, 1440, 5_200_000..20_800_000),
            Triple(1920, 1536, 5_350_000..21_400_000),
            Triple(2560, 1440, 6_000_000..24_000_000),
            Triple(3840, 2160, 8_000_000..32_000_000),
            Triple(Int.MAX_VALUE, Int.MAX_VALUE, 8_000_000..32_000_000),
        )
        for ((w, h, expected) in cases) {
            val budget = RecordingBitrate(w, h)
            assertEquals("${w}x$h min", expected.first, budget.minimum)
            assertEquals("${w}x$h max", expected.last, budget.maximum)
            assertEquals("${w}x$h single", expected.last / 4, budget.singleCamera)
        }
        val rotated = RecordingBitrate(1536, 1920)
        assertEquals(RecordingBitrate(1920, 1536).minimum, rotated.minimum)
        assertEquals(RecordingBitrate(1920, 1536).maximum, rotated.maximum)
    }

    @Test fun onlyTheIntersectionWithHardwareLimitsMayBeUsed() {
        val budget = RecordingBitrate(1920, 1536)
        assertEquals(5_350_000..20_000_000, budget.supportedRange(10_000..20_000_000))
        assertEquals(15_000_000..21_400_000, budget.supportedRange(15_000_000..60_000_000))
        assertTrue(budget.supportedRange(1..5_349_999).isEmpty())
        assertTrue(budget.supportedRange(21_500_000..60_000_000).isEmpty())
    }
}
