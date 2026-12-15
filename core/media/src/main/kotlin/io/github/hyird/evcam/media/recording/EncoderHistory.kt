package io.github.hyird.evcam.media.recording

/** A device capability hint is weaker than an observed failure. Never persist this across processes. */
internal class EncoderHistory {
    private data class Key(val codec: String, val hevc: Boolean, val width: Int, val height: Int)
    private val rejectedDual = mutableSetOf<Key>()
    private val preferredDual = mutableSetOf<Key>()
    private fun EncodingProfile.key() = Key(codecName, hevc, width, height)

    fun rejectDual(profile: EncodingProfile) {
        if (profile.dual) rejectedDual.add(profile.key())
    }

    fun preferDual(profile: EncodingProfile) {
        if (!profile.dual) preferredDual.add(profile.key())
    }

    fun filter(candidates: ArrayDeque<EncodingProfile>): ArrayDeque<EncodingProfile> {
        if (rejectedDual.isNotEmpty()) candidates.removeAll { it.dual && it.key() in rejectedDual }
        if (preferredDual.isEmpty()) return candidates
        val ordered = ArrayList<EncodingProfile>(candidates.size)
        var i = 0
        val list = candidates.toList()
        while (i < list.size) {
            val current = list[i]
            val next = list.getOrNull(i + 1)
            if (!current.dual && next != null && next.dual && current.key() == next.key() &&
                current.key() in preferredDual) {
                ordered.add(next)
                ordered.add(current)
                i += 2
            } else {
                ordered.add(current)
                i += 1
            }
        }
        return ArrayDeque(ordered)
    }
}
