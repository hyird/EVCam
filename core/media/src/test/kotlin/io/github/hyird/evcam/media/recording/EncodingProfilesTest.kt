package io.github.hyird.evcam.media.recording

import io.github.hyird.evcam.domain.settings.RecordingCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EncodingProfilesTest {
    @Test fun manualFormatStartsSingleAndKeepsDualFallbackBeforeOtherCodecs() {
        for (selection in listOf(RecordingCodec.AVC, RecordingCodec.HEVC)) {
            val encoders = EncodingProfiles(1920, 1080, 30, selection)
            val hevc = selection == RecordingCodec.HEVC
            encoders.add("other", !hevc, true, 1..30_000_000, 4) { _, _ -> 1..60 }
            encoders.add("primary", hevc, true, 1..30_000_000, 2) { _, _ -> 1..30 }
            encoders.add("secondary", hevc, true, 1..30_000_000, 1) { _, _ -> 1..30 }
            encoders.add("software", hevc, false, 1..30_000_000, 4) { _, _ -> 1..30 }
            val candidates = encoders.ranked()
            val first = candidates.removeFirst()
            assertFalse(first.dual)
            assertEquals("primary", first.codecName)
            assertEquals(hevc, first.hevc)
            assertEquals(first.copy(dual = true), candidates.removeFirst())
            assertEquals(listOf("secondary", "software"), candidates.map { it.codecName })
            assertTrue(candidates.all { !it.dual && it.hevc == hevc })
        }
    }

    @Test fun historyPromotesDualOnMissingIdrAndDropsDualOnRejectionWithoutEmptyingCandidates() {
        fun discover(width: Int = 1920): ArrayDeque<EncodingProfile> {
            val encoders = EncodingProfiles(width, 1080, 30)
            for (name in listOf("primary", "other")) for (hevc in listOf(true, false)) {
                encoders.add(name, hevc, true, 1..30_000_000, 2) { _, _ -> 1..30 }
            }
            return encoders.ranked()
        }
        val history = EncoderHistory()
        val single = discover().first()
        assertFalse(single.dual)
        history.preferDual(single)
        val rediscovered = discover()
        val expectedSingle = rediscovered.first()
        val expectedDual = rediscovered.elementAt(1)
        val promoted = history.filter(rediscovered)
        assertEquals(expectedDual, promoted.first())
        assertEquals(expectedSingle, promoted.elementAt(1))
        assertFalse(history.filter(discover(1440)).first().dual)

        // If the promoted dual mode later congests or fails, rejection overrides preference.
        val failedDual = promoted.first()
        history.rejectDual(failedDual)
        val afterRejection = discover()
        val expectedFallback = afterRejection.first()
        val retry = history.filter(afterRejection)
        assertEquals(expectedFallback, retry.first())
        assertFalse(retry.any { it.dual && it.codecName == failedDual.codecName && it.hevc == failedDual.hevc })
        assertTrue(retry.any { it.dual && it.codecName == failedDual.codecName && it.hevc != failedDual.hevc })
        assertTrue(retry.any { it.dual && it.codecName != failedDual.codecName && it.hevc == failedDual.hevc })
        assertFalse(EncoderHistory().filter(discover()).first().dual)
    }

    @Test fun manualSelectionDoesNotSubstituteAnotherFormatWhenUnavailable() {
        val encoders = EncodingProfiles(1920, 1440, 30, RecordingCodec.HEVC)
        encoders.add("avc", false, true, 1..30_000_000, 2) { _, _ -> 1..60 }
        encoders.add("limited.hevc", true, true, 1..4_199_999, 2) { _, _ -> 1..60 }
        assertTrue(encoders.ranked().isEmpty())
    }

    @Test fun autoPrefersHardwareHevcThenPairsSingleAndDualForMultiInstanceCodecs() {
        val encoders = EncodingProfiles(1280, 720, 30)
        encoders.add("hevc", true, true, 1..20_000_000, 1) { _, _ -> 1..30 }
        encoders.add("avc", false, true, 1..20_000_000, 2) { _, _ -> 1..30 }
        val candidates = encoders.ranked()
        assertEquals(listOf("hevc", "avc", "avc"), candidates.map { it.codecName })
        assertEquals(listOf(false, false, true), candidates.map { it.dual })
    }

    @Test fun recoveryCanOnlySwitchCodecsAtTheRequestedResolution() {
        val encoders = EncodingProfiles(1920, 1080, 60)
        val bitrates = 1..50_000_000
        encoders.add("soft.hevc", true, false, bitrates) { _, _ -> 1..60 }
        encoders.add("soft.avc", false, false, bitrates) { _, _ -> 1..60 }
        encoders.add("hw.avc", false, true, bitrates) { _, _ -> 1..60 }
        encoders.add("hw.hevc", true, true, bitrates) { _, _ -> 1..60 }
        encoders.add("limited", true, true, bitrates) { _, _ -> 1..30 }
        val candidates = encoders.ranked()
        for (name in listOf("hw.hevc", "hw.avc", "limited", "soft.avc", "soft.hevc")) {
            val profile = candidates.removeFirst()
            assertEquals(name, profile.codecName)
            assertEquals(1920, profile.width)
            assertEquals(1080, profile.height)
        }
        assertTrue(candidates.isEmpty())
    }

    @Test fun neverTrimsMisalignedEdgesOrSubstitutesASmallerSurface() {
        val encoders = EncodingProfiles(1920, 1080, 30)
        encoders.add("small", false, true, 1..20_000_000) { w, h -> if (w <= 1280 && h <= 720) 1..30 else null }
        encoders.add("aligned", false, true, 1..20_000_000) { _, h -> if (h % 16 == 0) 1..30 else null }
        encoders.add("fractional", true, true, 1..8_000_000) { _, _ -> 1..0 }
        assertTrue(encoders.ranked().isEmpty())
    }

    @Test fun hardwareBelowResolutionFloorIsExcludedForBothFormats() {
        val high = EncodingProfiles(1920, 1440, 1)
        high.add("avc", false, true, 1..5_199_999) { _, _ -> 1..60 }
        high.add("hevc", true, true, 1..5_199_999) { _, _ -> 1..60 }
        high.add("usable", true, false, 1..5_200_000) { _, _ -> 1..30 }
        val highProfile = high.ranked().single()
        assertEquals("usable", highProfile.codecName)
        assertEquals(5_200_000, highProfile.bitrate)

        val low = EncodingProfiles(1280, 720, 30)
        low.add("tooLow", true, true, 1..2_999_999) { _, _ -> 1..30 }
        low.add("hd", true, true, 1..10_000_000) { _, _ -> 1..30 }
        val lowProfile = low.ranked().single()
        assertEquals("hd", lowProfile.codecName)
        assertEquals(3_000_000..10_000_000, lowProfile.bitrates)
        assertEquals(10_000_000, lowProfile.bitrate)
    }

    @Test fun bothFormatsAndSingleFallbackShareOneBudgetRegardlessOfRateHint() {
        val encoders = EncodingProfiles(1920, 1536, 60)
        encoders.add("hevc", true, true, 1..50_000_000, 2, cbr = true) { _, _ -> 12..30 }
        encoders.add("avc", false, true, 1..50_000_000, 2, cbr = false) { _, _ -> 12..60 }
        val profiles = encoders.ranked()
        assertEquals(listOf(60, 60, 30, 30), profiles.map { it.rateHint })
        assertEquals(listOf(false, false, true, true), profiles.map { it.cbr })
        for (profile in profiles) {
            assertEquals(5_350_000..21_400_000, profile.bitrates)
            assertEquals(21_400_000, profile.bitrate)
        }
    }

    @Test fun prefersCbrWithinSameHardwareAndFormatTier() {
        val encoders = EncodingProfiles(1920, 1080, 30)
        encoders.add("hw.vbr", true, true, 1..30_000_000, 2, cbr = false) { _, _ -> 1..30 }
        encoders.add("hw.cbr", true, true, 1..30_000_000, 1, cbr = true) { _, _ -> 1..30 }
        val profiles = encoders.ranked()
        assertEquals(listOf("hw.cbr", "hw.vbr", "hw.vbr"), profiles.map { it.codecName })
        assertEquals(listOf(true, false, false), profiles.map { it.cbr })
    }
}
