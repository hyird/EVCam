package io.github.hyird.evcam.media.recording

/** A device capability hint is weaker than an observed failure. Never persist this across processes. */
internal class EncoderHistory {
    private data class Key(val codec: String, val hevc: Boolean, val width: Int, val height: Int)
    private val rejected = mutableSetOf<Key>()
    private fun EncodingProfile.key() = Key(codecName, hevc, width, height)

    fun rejectDual(profile: EncodingProfile) {
        if (profile.dual) rejected.add(profile.key())
    }

    fun filter(candidates: ArrayDeque<EncodingProfile>): ArrayDeque<EncodingProfile> {
        if (rejected.isNotEmpty()) candidates.removeAll { it.dual && it.key() in rejected }
        return candidates
    }
}
