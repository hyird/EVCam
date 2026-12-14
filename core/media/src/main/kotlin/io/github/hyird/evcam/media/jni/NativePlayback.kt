package io.github.hyird.evcam.media.jni

import io.github.hyird.evcam.domain.storage.PlaybackListEntry

internal object NativePlayback {
    val isLoaded = GlesNative.isLoaded

    external fun scan(
        directories: Array<String>,
        photos: Boolean,
        selection: Array<String>? = null,
    ): Array<PlaybackListEntry>

    external fun deleteVideo(directories: Array<String>, path: String): Boolean
    external fun setLocked(directories: Array<String>, path: String, locked: Boolean): Boolean
    external fun takeRemoved(): Array<String>?
    external fun recover(directories: Array<String>)
}
