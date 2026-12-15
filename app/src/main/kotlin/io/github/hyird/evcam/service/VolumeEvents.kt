package io.github.hyird.evcam.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.File

internal val usbRootPattern = Regex("/storage/[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}")

/** Pure path operations only: an eject may already have made the filesystem inaccessible. */
internal fun volumeRoot(path: String?): String? {
    if (path == null || !path.startsWith('/')) return null
    val root = File(path).toPath().normalize().toString()
    if (root == "/") return null
    return if (root.startsWith("/mnt/media_rw/")) {
        "/storage/" + root.removePrefix("/mnt/media_rw/")
    } else root
}

/** Confined to the service's main scope, including the return from verification. */
internal class VolumeEvents(
    private val scope: CoroutineScope,
    private val verifyMount: suspend (String) -> Boolean,
    private val onChange: (String?) -> Unit,
    private val recover: () -> Unit,
    private val refresh: () -> Unit,
) : AutoCloseable {
    private val pending = mutableMapOf<String, Job>()
    private var closed = false

    fun receive(path: String?, mounted: Boolean) {
        if (closed) return
        val root = volumeRoot(path) ?: return
        // FAT serials are case-insensitive, but the recording route needs the actual path.
        val key = if (usbRootPattern.matches(root)) root.uppercase() else root
        pending.remove(key)?.cancel()
        pending[key] = scope.launch {
            delay(350)
            val active = mounted && verifyMount(root)
            // A blocking platform query may finish after cancellation or even a remount.
            ensureActive()
            pending.remove(key)
            if (active) {
                onChange(null)
                recover()
            } else {
                refresh()
            }
        }
        if (!mounted) onChange(root)
    }

    override fun close() {
        closed = true
        pending.values.forEach { it.cancel() }
        pending.clear()
    }
}
