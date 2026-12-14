package io.github.hyird.evcam.update

internal class ReleaseVersion private constructor(
    val name: String,
    private val major: Int,
    private val minor: Int,
    private val patch: Int,
) : Comparable<ReleaseVersion> {
    private val tag = "$TAG_PREFIX$name"
    val assetName = "$tag.apk"
    val downloadUrl = "https://github.com/hyird/EVCam/releases/download/$tag/$assetName"

    override fun compareTo(other: ReleaseVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        return patch.compareTo(other.patch)
    }

    companion object {
        private const val TAG_PREFIX = "evcam-"
        private const val COMPONENT = "(0|[1-9][0-9]*)"
        private val pattern = Regex("$COMPONENT\\.$COMPONENT\\.$COMPONENT")

        fun parse(name: String): ReleaseVersion? {
            val parts = pattern.matchEntire(name)?.groupValues ?: return null
            return ReleaseVersion(
                name,
                parts[1].toIntOrNull() ?: return null,
                parts[2].toIntOrNull() ?: return null,
                parts[3].toIntOrNull() ?: return null,
            )
        }

        fun fromTag(tag: String): ReleaseVersion? =
            if (tag.startsWith(TAG_PREFIX)) parse(tag.substring(TAG_PREFIX.length)) else null
    }
}
