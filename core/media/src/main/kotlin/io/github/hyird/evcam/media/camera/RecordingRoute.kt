package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.platform.storage.StoragePathHelper.RecordingTarget
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation
import java.io.File

/** An eject can precede the filesystem reporting an error. Never keep writing to a disappearing mount. */
internal class RecordingRoute(preferred: StorageLocation) {
    var preferred = preferred
        private set
    private var usbRetryAt = 0L
    private var failedDirectory: File? = null
    private var publicationRetryAt = 0L

    fun refresh(preferred: StorageLocation) {
        this.preferred = preferred
        usbRetryAt = 0L
    }

    fun usbFailed(now: Long) { usbRetryAt = now + 30_000L }

    // A mount or settings change can identify another drive. It is not proof
    // that the same drive can publish MP4s, even if canWrite() succeeds.
    fun publicationFailed(target: RecordingTarget, now: Long, previous: Boolean = false) {
        if (target.location != StorageLocation.USB) return
        failedDirectory = target.directory
        publicationRetryAt = now + PUBLICATION_COOLDOWN_MS
        // The new destination may itself be a different, healthy USB drive.
        if (!previous) usbRetryAt = publicationRetryAt
    }

    fun excludedDirectory(now: Long): File? = if (now < publicationRetryAt) failedDirectory else null

    fun publicationVerified(target: RecordingTarget): Boolean {
        if (target.location != StorageLocation.USB || failedDirectory != target.directory) return false
        failedDirectory = null
        publicationRetryAt = 0
        return true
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
