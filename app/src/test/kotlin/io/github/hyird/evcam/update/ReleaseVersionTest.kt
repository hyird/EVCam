package io.github.hyird.evcam.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseVersionTest {
    @Test
    fun ignoresLegacyAndMalformedTagsAfterVersionReset() {
        for (tag in listOf(
            "v2.9.9", "V2.0.0", "2.0.0", "EVCam-v2.0.0", "evcam-v2.0.0",
            "evcam-1.2", "evcam-1.2.3.4", "evcam-1.02.3", "evcam-1.2.3-test-4",
            "evcam-1.2.3\n", "evcam-999999999999.0.0", "evcam-1.0.1/other",
        )) {
            assertNull(tag, ReleaseVersion.fromTag(tag))
        }
    }

    @Test
    fun ordersPublishedVersionsByNumericComponents() {
        val installed = requireNotNull(ReleaseVersion.parse("1.0.0"))
        val candidates = listOf("1.9.12", "1.0.0", "0.99.99", "1.10.9", "1.10.11")
            .mapNotNull { ReleaseVersion.fromTag("evcam-$it") }
            .filter { it > installed }
            .sorted()
        assertEquals(listOf("1.9.12", "1.10.9", "1.10.11"), candidates.map { it.name })
        assertTrue(requireNotNull(ReleaseVersion.fromTag("evcam-2.0.0")) > candidates.last())
    }
}
