package io.github.hyird.evcam.platform.storage

import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import java.io.File

internal fun SettingsSnapshot.Storage.sameUsbPaths(other: SettingsSnapshot.Storage): Boolean =
    customUsbPath == other.customUsbPath && detectedUsbPath == other.detectedUsbPath

internal fun isReadableDirectory(dir: File): Boolean = dir.isDirectory && dir.canRead()

/** Both positive and negative results belong to the paths used by the probe. Directory I/O
 * runs outside the lock so an eject can invalidate even a blocked volume query. */
internal class UsbRootCache(private val elapsedMs: () -> Long) {
    private class Entry(val storage: SettingsSnapshot.Storage, val root: File?, val until: Long)
    private var entry: Entry? = null
    private var generation = 0L

    @Synchronized
    fun clear() {
        entry = null
        generation++
    }

    fun resolve(
        storage: SettingsSnapshot.Storage,
        external: () -> File?,
        mounts: () -> File?,
        remember: (String?) -> Unit,
    ): File? {
        val before: Long
        val hit = synchronized(this) {
            before = generation
            entry?.takeIf { storage.sameUsbPaths(it.storage) && elapsedMs() < it.until }
        }
        if (hit != null && (hit.root == null || isReadableDirectory(hit.root))) {
            return synchronized(this) { if (generation == before) hit.root else null }
        }
        // Android may need to provision the app directory first. Only then fall back to the
        // snapshot's last detected mount or the mount table on head units omitting a volume.
        val custom = configuredRoot(storage.customUsbPath)
        val detected = custom ?: external() ?: configuredRoot(storage.detectedUsbPath) ?: mounts()
        synchronized(this) {
            if (generation != before) return null
            if (custom == null && storage.detectedUsbPath != detected?.absolutePath) remember(detected?.absolutePath)
            entry = Entry(storage, detected, elapsedMs() + if (detected == null) 5_000L else 30_000L)
        }
        return detected
    }

    private fun configuredRoot(path: String?): File? {
        if (path == null || '\u0000' in path) return null
        val root = File(path)
        if (!root.isAbsolute || root.parent == null || root.toPath().normalize().toFile() != root) return null
        return root.takeIf(::isReadableDirectory)
    }
}
