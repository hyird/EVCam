package io.github.hyird.evcam.media.playback

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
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

    suspend fun edit(apply: () -> Boolean): Boolean {
        if (!permits.tryAcquire()) return false
        // A cancelled await detaches the UI without cancelling the write or releasing
        // its slot early. The process job captures no Activity or result listener.
        return process.async(index) {
            try {
                attempt(false, apply)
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
    enum class Refresh { PERIODIC, RECOVERY }

    @Volatile var recordingActive = false
    private var recoveryQueued = false
    private var recovering = false
    private var queuedRefresh: Refresh? = null
    private var refreshing = false
    private var lastScanMs: Long? = null

    // A mount while already running needs one more pass with the new roots.
    @Synchronized fun requestRecovery(): Boolean {
        if (recoveryQueued) return false
        recoveryQueued = true
        return true
    }

    @Synchronized fun beginRecovery() {
        recoveryQueued = false
        recovering = true
    }

    @Synchronized fun finishRecovery() {
        recovering = false
    }

    @Synchronized fun requestRefresh(reason: Refresh, nowMs: Long): Boolean {
        if (reason == Refresh.PERIODIC && !canRefresh(nowMs)) return false
        val enqueue = queuedRefresh == null
        if (enqueue || reason == Refresh.RECOVERY) queuedRefresh = reason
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
