package io.github.hyird.evcam.domain.storage

data class PlaybackListEntry(
    val key: String,
    val path: String,
    val length: Long,
    val modified: Long,
    val thumbnailPath: String? = null,
    val thumbnailModified: Long = 0L,
    val locked: Boolean = false,
)
