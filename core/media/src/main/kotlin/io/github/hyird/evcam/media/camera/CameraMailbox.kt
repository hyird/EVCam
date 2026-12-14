package io.github.hyird.evcam.media.camera

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** One consumer, even across suspension. Replace slider/settings updates, not lease or lock operations. */
internal class CameraMailbox {
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var pending = linkedMapOf<Any, suspend () -> Unit>()

    @Synchronized
    fun send(key: Any? = null, action: suspend () -> Unit) {
        if (key != null) pending.remove(key) // The replacement belongs at its latest position in the batch.
        pending[key ?: Any()] = action
        wake.trySend(Unit)
    }

    suspend fun receive(timeoutMs: Long) {
        if (timeoutMs == Long.MAX_VALUE) wake.receive()
        // A receive racing the deadline may consume its wakeup and then be cancelled.
        // Always check the batch before returning to a potentially unbounded wait.
        else withTimeoutOrNull(timeoutMs) { wake.receive() }
        val batch = synchronized(this) {
            if (pending.isEmpty()) return
            pending.also { pending = linkedMapOf() }
        }
        for (action in batch.values) {
            currentCoroutineContext().ensureActive()
            action()
        }
    }
}
