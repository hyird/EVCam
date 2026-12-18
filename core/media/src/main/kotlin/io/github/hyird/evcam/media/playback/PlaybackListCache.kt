package io.github.hyird.evcam.media.playback

import android.content.Context
import android.os.SystemClock
import android.util.AtomicFile
import io.github.hyird.evcam.domain.storage.PlaybackEdit
import io.github.hyird.evcam.domain.storage.PlaybackEditResult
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
internal class PlaybackListCache(
    private val onScan: () -> Unit,
    private val onIndexRead: () -> Unit,
) {
    private val newestFirst = compareByDescending<PlaybackListEntry> { it.key }.thenByDescending { it.path }
    private class Snapshot(val roots: Array<String>, val entries: List<PlaybackListEntry>)
    @Volatile private var current: Snapshot? = null
    private var needsScan = false

    // A failed scan may already have consumed a removal delta. Don't trust the old
    // snapshot or the persisted path hint when the volume next becomes readable.
    fun invalidate() {
        current = null
        needsScan = true
    }

    // UI delivery is the only cross-thread read. Never wait for a scan or a disk write here.
    fun isCurrent(entries: List<PlaybackListEntry>): Boolean = (current?.entries ?: emptyList()) === entries

    fun videos(context: Context, refresh: Boolean): List<PlaybackListEntry> {
        if (!NativePlayback.isLoaded) return emptyList()
        val roots = videoRoots(context)
        val previous = current
        val removed = NativePlayback.takeRemoved()
        if (!refresh && previous != null && previous.roots.contentEquals(roots) && removed != null) {
            if (removed.isEmpty()) return previous.entries
            return reconcile(context, roots, previous.entries, removed.toHashSet())
        }
        if (!refresh && !needsScan && previous == null && removed != null) {
            val paths = readIndex(context)
            if (paths != null) {
                val files = NativePlayback.scan(roots, photos = false, selection = paths)
                if (files.size == paths.size && NativePlayback.takeRemoved()?.isEmpty() == true) {
                    val entries = files.ordered()
                    current = Snapshot(roots, entries)
                    // Valid paths do not prove the index covers the currently mounted library.
                    onIndexRead()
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
        return previous !== current
    }

    fun edit(context: Context, edit: PlaybackEdit): PlaybackEditResult {
        if (!NativePlayback.isLoaded) return PlaybackEditResult.IO
        val roots = videoRoots(context)
        val result = when (edit) {
            is PlaybackEdit.Delete -> NativePlayback.deleteVideo(roots, edit.target)
            is PlaybackEdit.SetLocked -> NativePlayback.setLocked(roots, edit.target, edit.locked)
            is PlaybackEdit.Snapshot -> return PlaybackImages.saveSnapshot(context, roots, edit)
        }
        val previous = current
        if (previous != null && previous.roots.contentEquals(roots)) {
            // Even a failed marker sync can change the visible lock. Never apply an
            // old edit result to a new recording that has acquired the same path.
            try {
                reconcile(context, roots, previous.entries, setOf(edit.target.path))
            } catch (error: IOException) {
                invalidate()
                AppLog.w(TAG, "Cannot refresh edited recording", error)
            }
        } else {
            current = null
        }
        return result
    }

    fun segmentsFinalized(context: Context, batch: PendingSegments.Batch): Boolean {
        if (!NativePlayback.isLoaded) return false
        val roots = videoRoots(context)
        val previous = current
        val removed = NativePlayback.takeRemoved()
        if (batch.rescan || previous == null || !previous.roots.contentEquals(roots) || removed == null) {
            scan(context, roots)
        } else {
            val changed = removed.toHashSet()
            changed.addAll(batch.paths)
            reconcile(context, roots, previous.entries, changed)
        }
        return previous !== current
    }

    // Both publication and removal deltas name paths, not identities. A later
    // publication may already have reused a removed path before this lane runs.
    private fun reconcile(
        context: Context, roots: Array<String>, previous: List<PlaybackListEntry>, changed: Set<String>,
    ): List<PlaybackListEntry> {
        val updates = NativePlayback.scan(roots, photos = false, selection = changed.toTypedArray())
        val entries = previous.filterNotTo(ArrayList(previous.size + updates.size)) { it.path in changed }
        if (updates.size == 1) {
            val entry = updates[0]
            entries.add(-entries.binarySearch(entry, newestFirst) - 1, entry)
        } else if (updates.isNotEmpty()) {
            entries.addAll(updates)
            entries.sortWith(newestFirst)
        }
        return publish(context, roots, entries)
    }

    private fun scan(context: Context, roots: Array<String>): List<PlaybackListEntry> {
        val startedMs = SystemClock.elapsedRealtime()
        val files = NativePlayback.scan(roots, photos = false)
        // The writer can reclaim files while a USB directory walk is in progress.
        // Reconcile those deltas before exposing the result; overflow needs a fresh walk.
        val removed = NativePlayback.takeRemoved()
        val result = when {
            removed == null -> publish(context, roots, NativePlayback.scan(roots, photos = false).ordered())
            removed.isEmpty() -> publish(context, roots, files.ordered())
            else -> reconcile(context, roots, files.ordered(), removed.toHashSet())
        }
        val elapsedMs = SystemClock.elapsedRealtime() - startedMs
        if (elapsedMs >= 50L) {
            AppLog.perf(TAG, "scanVideos", elapsedMs, "count=${result.size} roots=${roots.size} rescan=${removed == null}")
        }
        needsScan = false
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
