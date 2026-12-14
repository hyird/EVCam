package io.github.hyird.evcam.media.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureRateTest {
    private fun select(durationNs: Long, vararg rates: IntRange) =
        fastestRange(rates, sensorCeiling(durationNs), { it.first }, { it.last })

    @Test fun fastestAdvertisedRangeWinsBeforeStability() {
        assertEquals(30..60, select(0, 15..15, 25..25, 30..30, 30..60, 15..60))
        assertEquals(60..60, select(16_666_667, 60..60, 30..60, 25..25))
        assertEquals(120..120, select(0, 60..60, 120..120, 30..120))
    }

    @Test fun chosenSurfaceSizeCanRuleOutFasterFixedModes() {
        assertEquals(30..30, select(33_333_334, 60..60, 30..60, 30..30, 15..30))
        assertEquals(15..60, select(40_000_000, 15..60, 15..15, 30..30))
        assertNull(select(40_000_000, 60..60))
        assertNull(select(0))
    }
}
