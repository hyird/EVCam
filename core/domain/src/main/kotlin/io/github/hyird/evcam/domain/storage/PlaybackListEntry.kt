package io.github.hyird.evcam.domain.storage

/** The scan result, never reconstructed from a path or a display timestamp. */
data class PlaybackIdentity(
    val path: String,
    val directoryDevice: Long,
    val directoryInode: Long,
    val device: Long,
    val inode: Long,
    val length: Long,
    val modifiedSeconds: Long,
    val modifiedNanos: Long,
    val changedSeconds: Long,
    val changedNanos: Long,
)

data class PlaybackListEntry(
    val key: String,
    val identity: PlaybackIdentity,
    val thumbnailPath: String? = null,
    val thumbnailModified: Long = 0L,
    val locked: Boolean = false,
) {
    val path: String get() = identity.path

    constructor(
        key: String, path: String, directoryDevice: Long, directoryInode: Long,
        device: Long, inode: Long, length: Long, modifiedSeconds: Long, modifiedNanos: Long,
        changedSeconds: Long, changedNanos: Long, thumbnailPath: String?, thumbnailModified: Long, locked: Boolean,
    ) : this(
        key,
        PlaybackIdentity(path, directoryDevice, directoryInode, device, inode, length,
            modifiedSeconds, modifiedNanos, changedSeconds, changedNanos),
        thumbnailPath, thumbnailModified, locked,
    )
}

sealed class PlaybackEdit(val target: PlaybackIdentity) {
    class Delete(target: PlaybackIdentity) : PlaybackEdit(target)
    class SetLocked(target: PlaybackIdentity, val locked: Boolean) : PlaybackEdit(target)
    class Snapshot(target: PlaybackIdentity, val positionMs: Int) : PlaybackEdit(target)
}

enum class PlaybackEditResult { APPLIED, STALE, LOCKED, MISSING, IO }
