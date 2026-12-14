package io.github.hyird.evcam.service.avoidance

import io.github.hyird.evcam.service.keepalive.KeepAliveAccessibilityService
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class ForegroundTargetDetector(
    private val scope: CoroutineScope,
    private val foregroundAppMonitor: ForegroundAppMonitor,
) {
    private val queries = Dispatchers.IO.limitedParallelism(1)
    private var observation: Job? = null

    fun start(targets: List<String>, onResult: (String?) -> Unit) {
        cancel()
        observation = scope.launch {
            val source = ForegroundObservation({ foregroundAppMonitor.findForegroundTarget(targets) }, onResult)
            KeepAliveAccessibilityService.setWindowListener(source::refresh)
            try {
                source.collect(queries)
            } finally {
                if (observation === coroutineContext.job) {
                    KeepAliveAccessibilityService.setWindowListener(null)
                    observation = null
                }
            }
        }
    }

    fun cancel() {
        val current = observation ?: return
        observation = null
        KeepAliveAccessibilityService.setWindowListener(null)
        current.cancel()
    }
}

/** One sample or result at a time. Window changes accelerate the bounded fallback timer. */
internal class ForegroundObservation(
    private val sample: () -> String?,
    private val onResult: (String?) -> Unit,
) {
    private val changes = Channel<Unit>(Channel.CONFLATED)

    fun refresh() {
        changes.trySend(Unit)
    }

    suspend fun collect(queries: CoroutineDispatcher) {
        val policy = currentCoroutineContext().minusKey(Job)
        withContext(queries) {
            var first = true
            var target: String? = null
            while (isActive) {
                changes.tryReceive()
                val result = sample()
                ensureActive()
                if (first || result != target) {
                    val delivered = withContext(policy) publish@{
                        // Don't release recording on a negative superseded by a newer window.
                        if (result == null && changes.tryReceive().isSuccess) return@publish false
                        onResult(result)
                        true
                    }
                    if (!delivered) continue
                    first = false
                    target = result
                }
                withTimeoutOrNull(if (target == null) IDLE_CHECK_INTERVAL_MS else ACTIVE_CHECK_INTERVAL_MS) {
                    changes.receive()
                }
            }
        }
    }

    private companion object {
        const val ACTIVE_CHECK_INTERVAL_MS = 300L
        const val IDLE_CHECK_INTERVAL_MS = 500L
    }
}
