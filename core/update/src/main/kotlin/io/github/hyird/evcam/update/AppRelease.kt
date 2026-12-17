package io.github.hyird.evcam.update

import org.json.JSONException
import org.json.JSONObject

class AppRelease private constructor(
    val versionName: String,
    internal val versionCode: Long,
    internal val size: Long,
    internal val sha256: String,
    val notes: String,
) {
    internal val assetName = "evcam-$versionName.apk"

    companion object {
        private const val COMPONENT = "(0|[1-9][0-9]*)"
        private val versionPattern = Regex("$COMPONENT\\.$COMPONENT\\.$COMPONENT")
        private val digestPattern = Regex("[0-9a-fA-F]{64}")

        internal fun parse(text: String): AppRelease {
            val json = JSONObject(text)
            val name = json.get("versionName") as? String ?: throw JSONException("Invalid versionName")
            val sha256 = json.get("sha256") as? String ?: throw JSONException("Invalid sha256")
            if (!versionPattern.matches(name) || name.split('.').any { it.toIntOrNull() == null }) {
                throw JSONException("Invalid versionName")
            }
            if (!digestPattern.matches(sha256)) throw JSONException("Invalid sha256")
            val notes = json.opt("notes") ?: ""
            if (notes !is String) throw JSONException("Invalid notes")
            return AppRelease(name, json.positiveLong("versionCode"), json.positiveLong("size"), sha256.lowercase(), notes)
        }

        // JSONObject.getLong also accepts numeric strings and truncates fractional numbers.
        private fun JSONObject.positiveLong(key: String): Long {
            val value = get(key)
            if (value is Int && value > 0) return value.toLong()
            if (value is Long && value > 0) return value
            throw JSONException("Invalid $key")
        }
    }
}
