package io.github.hyird.evcam.media.playback

import io.github.hyird.evcam.domain.storage.PlaybackIdentity
import io.github.hyird.evcam.domain.storage.PlaybackListEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Never attach a capture to a later occupant of the same filename. Without an identity, decode instead. */
internal class ThumbnailTask(val path: String, val identity: PlaybackIdentity?, rgba: ByteArray?) {
    var pixels: ByteArray? = if (identity?.path == path) rgba else null
        private set

    fun release() {
        pixels = null
    }
}

/** The running capture counts against the same bound as the waiting captures. No queued job owns pixels. */
internal class ThumbnailScheduler(
    private val process: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val recording: () -> Boolean,
    private val lookup: (String) -> PlaybackListEntry?,
    private val generate: (PlaybackIdentity, ByteArray?) -> Boolean,
    private val published: (String) -> Unit,
    private val report: (Exception) -> Unit,
    private val capacity: Int = 16,
) {
    private val waiting = LinkedHashMap<String, ThumbnailTask>()
    private var running: ThumbnailTask? = null
    private val generating = ConcurrentHashMap<PlaybackIdentity, CompletableDeferred<File?>>()

    init { require(capacity > 0) }

    fun offer(task: ThumbnailTask) {
        synchronized(this) {
            val active = running
            if (!process.isActive) return task.release()
            if (active != null) {
                if (capacity == 1 || task.identity != null && active.identity == task.identity) return task.release()
                waiting.remove(task.path)?.release()
                if (waiting.size == capacity - 1) {
                    // The oldest waiting row falls back to read-through generation in the grid.
                    waiting.remove(waiting.keys.first())!!.release()
                }
                waiting[task.path] = task
                return
            }
            running = task
        }
        start(task)
    }

    private fun start(task: ThumbnailTask) {
        process.launch(dispatcher) {
            // Avoid competing with the next segment's IDR and file setup when a decode is needed.
            if (task.pixels == null && recording()) delay(2_500L)
            if (thumbnail(task.path, task.identity, task.pixels) != null) published(task.path)
        }.invokeOnCompletion {
            // Completion, not dequeue, returns the slot. This covers pre-dispatch cancellation too.
            val next = synchronized(this) {
                task.release()
                if (!process.isActive) {
                    waiting.values.forEach(ThumbnailTask::release)
                    waiting.clear()
                }
                running = if (waiting.isEmpty()) null else waiting.remove(waiting.keys.first())
                running
            }
            if (next != null) start(next)
        }
    }

    // A visible row never waits behind the background backlog. Both use the shared decoder budget.
    suspend fun ensure(video: PlaybackIdentity): File? = withContext(dispatcher) {
        thumbnail(video.path, video, null)
    }

    private suspend fun thumbnail(path: String, expected: PlaybackIdentity?, pixels: ByteArray?): File? =
        storageAttempt(null, report) {
            val entry = lookup(path) ?: return@storageAttempt null
            val video = entry.identity
            if (expected != null && video != expected) return@storageAttempt null
            entry.thumbnailPath?.let { return@storageAttempt File(it) }

            // Only active decoder owners enter this map; it holds no captures or pending tasks.
            val result = CompletableDeferred<File?>()
            generating.putIfAbsent(video, result)?.let { return@storageAttempt it.await() }
            var file: File? = null
            try {
                if (generate(video, pixels)) {
                    val current = lookup(path)
                    if (current?.identity == video) file = current.thumbnailPath?.let(::File)
                }
                file
            } finally {
                generating.remove(video, result)
                result.complete(file)
            }
        }
}
