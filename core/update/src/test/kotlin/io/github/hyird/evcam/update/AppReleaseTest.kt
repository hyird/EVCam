package io.github.hyird.evcam.update

import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AppReleaseTest {
    private fun valid() = JSONObject()
        .put("versionName", "1.0.1")
        .put("versionCode", 2)
        .put("size", 15672832)
        .put("sha256", "AB".repeat(32))
        .put("notes", "优化录制流畅度")

    @Test
    fun derivesSafeAssetNameAndNormalizesDigest() {
        val release = AppRelease.parse(valid().put("apkUrl", "https://example.org/other.apk").toString())
        assertEquals("evcam-1.0.1.apk", release.assetName)
        assertEquals("ab".repeat(32), release.sha256)
        assertEquals("优化录制流畅度", release.notes)
    }

    @Test
    fun rejectsInvalidPathsDigestsAndLossyNumbers() {
        for (name in listOf("../1.2.3", "1.02.3", "evcam-1.0.0", "1.2.3\n", "1.2.3/other", "1.0", "1.2.3-beta")) {
            assertThrows(JSONException::class.java) { AppRelease.parse(valid().put("versionName", name).toString()) }
        }
        for (digest in listOf("", "a".repeat(63), "g".repeat(64), "a".repeat(65))) {
            assertThrows(JSONException::class.java) { AppRelease.parse(valid().put("sha256", digest).toString()) }
        }
        for (key in listOf("versionCode", "size")) {
            for (value in listOf(0, -1, 2.5, "3", true, JSONObject.NULL)) {
                assertThrows(JSONException::class.java) { AppRelease.parse(valid().put(key, value).toString()) }
            }
        }
    }
}
