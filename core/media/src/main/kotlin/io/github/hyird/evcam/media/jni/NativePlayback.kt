package io.github.hyird.evcam.media.jni

import io.github.hyird.evcam.domain.storage.PlaybackEditResult
import io.github.hyird.evcam.domain.storage.PlaybackIdentity
import io.github.hyird.evcam.domain.storage.PlaybackListEntry

internal object NativePlayback {
    val isLoaded = GlesNative.isLoaded

    external fun scan(
        directories: Array<String>,
        photos: Boolean,
        selection: Array<String>? = null,
    ): Array<PlaybackListEntry>

    fun deleteVideo(directories: Array<String>, target: PlaybackIdentity) = edit(directories, target, DELETE)

    fun setLocked(directories: Array<String>, target: PlaybackIdentity, locked: Boolean) =
        edit(directories, target, if (locked) LOCK else UNLOCK)

    private const val DELETE = 0
    private const val LOCK = 1
    private const val UNLOCK = 2

    private fun edit(directories: Array<String>, target: PlaybackIdentity, operation: Int): PlaybackEditResult =
        with(target) {
            when (editVideo(directories, operation, path, directoryDevice, directoryInode, device, inode,
                length, modifiedSeconds, modifiedNanos, changedSeconds, changedNanos)) {
                0 -> PlaybackEditResult.APPLIED
                1 -> PlaybackEditResult.STALE
                2 -> PlaybackEditResult.LOCKED
                3 -> PlaybackEditResult.MISSING
                else -> PlaybackEditResult.IO
            }
        }

    private external fun editVideo(
        directories: Array<String>, operation: Int, path: String, directoryDevice: Long, directoryInode: Long,
        device: Long, inode: Long, length: Long, modifiedSeconds: Long, modifiedNanos: Long,
        changedSeconds: Long, changedNanos: Long,
    ): Int

    external fun takeRemoved(): Array<String>?
    external fun recover(directories: Array<String>)
}
