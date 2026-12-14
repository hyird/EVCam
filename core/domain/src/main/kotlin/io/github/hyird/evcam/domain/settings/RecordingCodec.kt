package io.github.hyird.evcam.domain.settings

enum class RecordingCodec {
    AUTO, AVC, HEVC;

    fun accepts(hevc: Boolean): Boolean = when (this) {
        AUTO -> true
        AVC -> !hevc
        HEVC -> hevc
    }
}
