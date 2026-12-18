package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.platform.storage.StoragePathHelper.RecordingTarget
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation
import java.io.File

/** Shared across pipelines. The lifetime owner commits these before permitting another writer. */
internal class RecordingSafety {
    private val publicationRetryAt = mutableMapOf<File, Long>()
    @Volatile var latest: File? = null

    @Synchronized fun quarantine(directory: File, until: Long) {
        publicationRetryAt[directory] = until
    }

    // An old pipeline's file drain and the replacement pipeline can run on distinct dispatchers.
    @Synchronized fun excludedDirectories(now: Long): Set<File> = if (publicationRetryAt.isEmpty()) emptySet() else buildSet {
        for ((directory, until) in publicationRetryAt) if (now < until) add(directory)
    }

    @Synchronized fun publicationVerified(target: RecordingTarget): Boolean =
        target.location == StorageLocation.USB && publicationRetryAt.remove(target.directory) != null
}

/** An eject can precede the filesystem reporting an error. Never keep writing to a disappearing mount. */
internal class RecordingRoute(preferred: StorageLocation, private val safety: RecordingSafety) {
    var preferred = preferred
        private set
    private var usbRetryAt = 0L

    fun refresh(preferred: StorageLocation) {
        this.preferred = preferred
        usbRetryAt = 0L
    }

    fun usbFailed(now: Long) { usbRetryAt = now + 30_000L }

    // A mount or settings change can identify another drive. It is not proof
    // that the same drive can publish MP4s, even if canWrite() succeeds.
    fun publicationFailed(target: RecordingTarget, now: Long, blockUsb: Boolean = true) {
        if (target.location != StorageLocation.USB) return
        val until = now + PUBLICATION_COOLDOWN_MS
        safety.quarantine(target.directory, until)
        // A delayed result may concern a different drive, even another USB drive.
        if (blockUsb) usbRetryAt = until
    }

    fun target(now: Long): StorageLocation =
        if (preferred == StorageLocation.USB && now < usbRetryAt) StorageLocation.INTERNAL else preferred

    fun affected(root: String, target: RecordingTarget): Boolean =
        target.location == StorageLocation.USB && target.directory.startsWith(File(root))

    fun eject(root: String, current: RecordingTarget, pending: RecordingTarget, now: Long): Boolean {
        val stop = affected(root, current)
        if (stop || affected(root, pending)) usbFailed(now)
        return stop
    }

    companion object {
        const val PUBLICATION_COOLDOWN_MS = 10 * 60_000L
    }
}
