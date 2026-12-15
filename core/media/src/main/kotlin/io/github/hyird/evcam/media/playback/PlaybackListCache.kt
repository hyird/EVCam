package io.github.hyird.evcam.media.playback

import android.content.Context
import android.os.SystemClock
import android.util.AtomicFile
import io.github.hyird.evcam.domain.storage.PlaybackListEntry
import io.github.hyird.evcam.media.jni.NativePlayback
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.storage.StoragePathHelper
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** The index lane alone consumes native removal deltas, edits files and publishes immutable lists. */
internal class PlaybackListCache(private val onScan: () -> Unit) {
    private val newestFirst = compareByDescending<PlaybackListEntry> { it.key }.thenByDescending { it.path }
    private class Snapshot(val roots: Array<String>, val entries: List<PlaybackListEntry>)
    @Volatile private var current: Snapshot? = null

    // UI delivery is the only cross-thread read. Never wait for a scan or a disk write here.
    fun isCurrent(entries: List<PlaybackListEntry>): Boolean = (current?.entries ?: emptyList()) === entries

    fun videos(context: Context, refresh: Boolean): List<PlaybackListEntry> {
        if (!NativePlayback.isLoaded) return emptyList()
        val roots = videoRoots(context)
        val previous = current
        val removed = NativePlayback.takeRemoved()
        if (!refresh && previous != null && previous.roots.contentEquals(roots) && removed != null) {
            if (removed.isEmpty()) return previous.entries
            val paths = removed.toHashSet()
            return publish(context, roots, previous.entries.filterNot { it.path in paths })
        }
        if (!refresh && previous == null && removed != null) {
            val paths = readIndex(context)
            if (paths != null) {
                val files = NativePlayback.scan(roots, photos = false, selection = paths)
                if (files.size == paths.size && NativePlayback.takeRemoved()?.isEmpty() == true) {
                    val entries = files.ordered()
                    current = Snapshot(roots, entries)
                    return entries
                }
            }
        }
        return scan(context, roots)
    }

    fun photos(context: Context): List<PlaybackListEntry> {
        if (!NativePlayback.isLoaded) return emptyList()
        val roots = StoragePathHelper.photoScanDirs(context).map { it.absolutePath }.toTypedArray()
        return NativePlayback.scan(roots, photos = true).ordered()
    }

    fun refresh(context: Context): Boolean {
        val previous = current
        videos(context, refresh = true)
        return previous != null && previous !== current
    }

    fun deleteVideo(context: Context, video: File): Boolean {
        if (!NativePlayback.isLoaded) return false
        val roots = videoRoots(context)
        val path = video.absolutePath
        if (!NativePlayback.deleteVideo(roots, path)) return false
        val previous = current
        if (previous != null && previous.roots.contentEquals(roots)) {
            publish(context, roots, previous.entries.filterNot { it.path == path })
        } else {
            current = null
        }
        return true
    }

    fun setLocked(context: Context, video: File, locked: Boolean): Boolean {
        if (!NativePlayback.isLoaded) return false
        val path = video.absolutePath
        val roots = videoRoots(context)
        if (!NativePlayback.setLocked(roots, path, locked)) return false
        val previous = current ?: return true
        val index = previous.entries.indexOfFirst { it.path == path }
        if (index >= 0 && previous.entries[index].locked != locked) {
            // The persistent index stores paths, not lock state.
            val entries = previous.entries.toMutableList()
            entries[index] = entries[index].copy(locked = locked)
            current = Snapshot(previous.roots, entries)
        }
        return true
    }

    fun segmentsFinalized(context: Context, batch: PendingSegments.Batch): Boolean {
        if (!NativePlayback.isLoaded) return false
        val roots = videoRoots(context)
        val previous = current
        val removed = NativePlayback.takeRemoved()
        if (batch.rescan || previous == null || !previous.roots.contentEquals(roots) || removed == null) {
            scan(context, roots)
        } else {
            // Revalidate even if a queued segment was deleted or locked before its event ran.
            val updates = NativePlayback.scan(roots, photos = false, selection = batch.paths)
            val replaced = removed.toHashSet()
            replaced.addAll(batch.paths)
            val entries = previous.entries.filterNotTo(ArrayList(previous.entries.size + updates.size)) {
                it.path in replaced
            }
            if (updates.size == 1) {
                val entry = updates[0]
                entries.add(-entries.binarySearch(entry, newestFirst) - 1, entry)
            } else if (updates.isNotEmpty()) {
                entries.addAll(updates)
                entries.sortWith(newestFirst)
            }
            publish(context, roots, entries)
        }
        return previous !== current
    }

    private fun scan(context: Context, roots: Array<String>): List<PlaybackListEntry> {
        val startedMs = SystemClock.elapsedRealtime()
        val files = NativePlayback.scan(roots, photos = false)
        // The writer can reclaim files while a USB directory walk is in progress.
        // Reconcile those deltas before exposing the result; overflow needs a fresh walk.
        val removed = NativePlayback.takeRemoved()
        val entries = when {
            removed == null -> NativePlayback.scan(roots, photos = false).ordered()
            removed.isEmpty() -> files.ordered()
            else -> {
                val paths = removed.toHashSet()
                files.filterNotTo(ArrayList(files.size)) { it.path in paths }.apply { sortWith(newestFirst) }
            }
        }
        val result = publish(context, roots, entries)
        val elapsedMs = SystemClock.elapsedRealtime() - startedMs
        if (elapsedMs >= 50L) {
            AppLog.perf(TAG, "scanVideos", elapsedMs, "count=${result.size} roots=${roots.size} rescan=${removed == null}")
        }
        onScan()
        return result
    }

    private fun Array<PlaybackListEntry>.ordered(): List<PlaybackListEntry> {
        sortWith(newestFirst)
        return asList()
    }

    private fun publish(context: Context, roots: Array<String>, entries: List<PlaybackListEntry>): List<PlaybackListEntry> {
        val previous = current
        if (previous != null && previous.roots.contentEquals(roots) && previous.entries == entries) return previous.entries
        current = Snapshot(roots, entries)
        // A newly generated thumbnail or a changed lock does not invalidate the path index.
        val old = previous?.entries
        if (old == null || old.size != entries.size || entries.indices.any { old[it].path != entries[it].path }) {
            writeIndex(context, entries)
        }
        return entries
    }

    // Store paths only. Never trust persisted metadata or thumbnail paths; native
    // validation obtains both from regular files under the currently mounted roots.
    private fun index(context: Context) = AtomicFile(File(context.cacheDir, "evcam-playback.index"))

    private fun readIndex(context: Context): Array<String>? = try {
        DataInputStream(index(context).openRead().buffered()).use { input ->
            val count = input.readInt()
            if (count <= 0) return null
            val paths = LinkedHashSet<String>()
            repeat(count) { if (!paths.add(input.readUTF())) return null }
            if (input.read() != -1) null else paths.toTypedArray()
        }
    } catch (_: FileNotFoundException) {
        null
    } catch (error: IOException) {
        AppLog.w(TAG, "Cannot read playback index; rescanning", error)
        null
    }

    private fun writeIndex(context: Context, entries: List<PlaybackListEntry>) {
        val index = index(context)
        var stream: java.io.FileOutputStream? = null
        try {
            stream = index.startWrite()
            val output = DataOutputStream(stream.buffered())
            output.writeInt(entries.size)
            for (entry in entries) output.writeUTF(entry.path)
            output.flush()
            index.finishWrite(stream)
        } catch (error: IOException) {
            if (stream != null) index.failWrite(stream)
            AppLog.w(TAG, "Cannot persist playback index", error)
        }
    }

    companion object {
        private const val TAG = "PlaybackIndex"

        fun videoRoots(context: Context) =
            StoragePathHelper.playbackScanDirs(context).map { it.absolutePath }.toTypedArray()
    }
}
