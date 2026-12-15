package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.platform.storage.StoragePathHelper.RecordingTarget
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation
import java.io.File

/** An eject can precede the filesystem reporting an error. Never keep writing to a disappearing mount. */
internal class RecordingRoute(preferred: StorageLocation) {
    var preferred = preferred
        private set
    private var usbRetryAt = 0L

    fun refresh(preferred: StorageLocation) {
        this.preferred = preferred
        usbRetryAt = 0L
    }

    fun usbFailed(now: Long) { usbRetryAt = now + 30_000L }

    fun target(now: Long): StorageLocation =
        if (preferred == StorageLocation.USB && now < usbRetryAt) StorageLocation.INTERNAL else preferred

    fun affected(root: String, target: RecordingTarget): Boolean =
        target.location == StorageLocation.USB && target.directory.startsWith(File(root))

    fun eject(root: String, current: RecordingTarget, pending: RecordingTarget, now: Long): Boolean {
        val stop = affected(root, current)
        if (stop || affected(root, pending)) usbFailed(now)
        return stop
    }
}
