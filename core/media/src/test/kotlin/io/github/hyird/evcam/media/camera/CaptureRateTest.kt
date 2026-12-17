package io.github.hyird.evcam.media.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureRateTest {
    private fun select(durationNs: Long, vararg rates: IntRange) =
        fastestRange(rates, sensorCeiling(durationNs), { it.first }, { it.last })

    private fun plans(
        privateNs: Long?, yuvNs: Long?, timedOut: CaptureFormat? = null,
    ) = capturePlans("left", 1920, 1080, arrayOf(15..30, 30..30, 60..60), { it.first }, { it.last }, timedOut) {
        when (it) {
            CaptureFormat.PRIVATE -> privateNs
            CaptureFormat.YUV_420_888 -> yuvNs
        }
    }

    @Test fun yuvOnlySizeNeverAttemptsPrivateEvenAfterFirstFrameTimeout() {
        val expected = CapturePlan("left", 1920, 1080, CaptureFormat.YUV_420_888, 15, 30, 25)
        assertEquals(expected, plans(null, 40_000_000).single())
        assertEquals(expected, plans(null, 40_000_000, CaptureFormat.YUV_420_888).single())
        assertEquals(emptyList<CapturePlan>(), plans(null, null))
    }

    @Test fun sameSizeFallbackUsesItsOwnDurationAndRange() {
        val primary = CapturePlan("left", 1920, 1080, CaptureFormat.PRIVATE, 60, 60, 60)
        val fallback = CapturePlan("left", 1920, 1080, CaptureFormat.YUV_420_888, 30, 30, 30)
        assertEquals(listOf(primary, fallback), plans(16_666_667, 33_333_334))
        assertEquals(listOf(fallback, primary), plans(16_666_667, 33_333_334, primary.format))
        assertEquals(primary, plans(0, null).single())
    }

    @Test fun fasterYuvWinsUnlessItTimedOutAndTiesPreferPrivate() {
        assertEquals(CaptureFormat.YUV_420_888, plans(33_333_334, 16_666_667).first().format)
        assertEquals(CaptureFormat.PRIVATE, plans(33_333_334, 16_666_667, CaptureFormat.YUV_420_888).first().format)
        assertEquals(CaptureFormat.PRIVATE, plans(33_333_334, 33_333_334).first().format)
    }

    @Test fun missingAeRangesUseDeviceDefaultWithoutInventingAnEncoderHint() {
        val plan = capturePlans<IntRange>("front", 640, 480, null, { it.first }, { it.last }, null) {
            if (it == CaptureFormat.PRIVATE) 0L else null
        }.single()
        assertEquals(CapturePlan("front", 640, 480, CaptureFormat.PRIVATE, 0, 0, 0), plan)
    }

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
