package io.github.hyird.evcam.media.playback

import io.github.hyird.evcam.domain.storage.PlaybackEditResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

/** Non-suspending index operations have one serial dispatcher. Screens own reads, not accepted edits. */
internal class PlaybackRequests(
    private val process: CoroutineScope,
    private val index: CoroutineDispatcher,
    capacity: Int,
    private val report: (Exception) -> Unit,
) {
    private val permits = Semaphore(capacity)

    suspend fun <T : Any> read(load: () -> T): T? {
        if (!permits.tryAcquire()) return null
        return try {
            withContext(index) { attempt(null, load) }
        } finally {
            permits.release()
        }
    }

    suspend fun edit(apply: () -> PlaybackEditResult): PlaybackEditResult {
        if (!permits.tryAcquire()) return PlaybackEditResult.IO
        // A cancelled await detaches the UI without cancelling the write or releasing
        // its slot early. The process job captures no Activity or result listener.
        return process.async(index) {
            try {
                attempt(PlaybackEditResult.IO, apply)
            } finally {
                permits.release()
            }
        }.await()
    }

    inline fun <T> attempt(failure: T, action: () -> T): T = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        report(error)
        failure
    }
}

/** Only scheduling state crosses threads. Neither volume discovery nor JNI runs under this monitor. */
internal class PlaybackMaintenance {
    enum class Refresh { PERIODIC, INDEX, RECOVERY }

    private val recording = MutableStateFlow(false)
    var recordingActive: Boolean
        get() = recording.value
        @Synchronized set(active) {
            // Keep even a very short start/stop visible to the returning JNI pass.
            if (active && recovering) interrupted = true
            recording.value = active
        }
    private var recoveryQueued = false
    private var recovering = false
    private var interrupted = false
    private var queuedRefresh: Refresh? = null
    private var refreshing = false
    private var lastScanMs: Long? = null

    // A mount while already running needs one more pass with the new roots.
    @Synchronized fun requestRecovery(): Boolean {
        if (recoveryQueued) return false
        recoveryQueued = true
        return true
    }

    // Leave the request queued while parked. Recheck on the recovery dispatcher
    // because a new writer may have started before the idle notification ran.
    suspend fun beginRecovery() {
        try {
            while (true) {
                recording.first { !it }
                synchronized(this) {
                    if (!recordingActive) {
                        recoveryQueued = false
                        recovering = true
                        interrupted = false
                        return
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            synchronized(this) { recoveryQueued = false }
            throw cancelled
        }
    }

    @Synchronized fun finishRecovery(): Boolean {
        recovering = false
        return !interrupted && !recoveryQueued
    }

    @Synchronized fun requestRefresh(reason: Refresh, nowMs: Long): Boolean {
        if (reason == Refresh.PERIODIC && !canRefresh(nowMs)) return false
        val enqueue = queuedRefresh == null
        if (enqueue || reason == Refresh.RECOVERY || queuedRefresh == Refresh.PERIODIC) queuedRefresh = reason
        return enqueue
    }

    @Synchronized fun beginRefresh(nowMs: Long): Refresh? {
        val reason = queuedRefresh ?: return null
        queuedRefresh = null
        if (reason == Refresh.PERIODIC && !canRefresh(nowMs)) return null
        refreshing = true
        return reason
    }

    @Synchronized fun finishRefresh() {
        refreshing = false
    }

    @Synchronized fun scanned(nowMs: Long) {
        lastScanMs = nowMs
    }

    private fun canRefresh(nowMs: Long): Boolean = !recordingActive && !recoveryQueued && !recovering &&
        !refreshing && (lastScanMs?.let { nowMs - it >= 60_000L } ?: true)
}

/** One outstanding drain per lane. Overflow invalidates the delta, never the recordings. */
internal class PendingSegments {
    class Batch(val paths: Array<String>, val rescan: Boolean)

    private val paths = LinkedHashSet<String>()
    private var overflow = false

    @Synchronized fun offer(path: String): Boolean {
        if (paths.size == 32) {
            if (path !in paths) overflow = true
            return false
        }
        return paths.add(path) && paths.size == 1
    }

    @Synchronized fun drain(): Batch {
        val batch = Batch(paths.toTypedArray(), overflow)
        paths.clear()
        overflow = false
        return batch
    }
}
