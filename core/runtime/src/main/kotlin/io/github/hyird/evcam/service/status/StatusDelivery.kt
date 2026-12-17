package io.github.hyird.evcam.service.status

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** One trailing delivery per consumer. Replacing a listener starts with the latest sample. */
class StatusDelivery(
    private val scope: CoroutineScope,
    private var delivered: RecordingUiState,
    private val intervalMs: Long,
    private val now: () -> Long,
    private var emit: ((RecordingUiState) -> Unit)?,
    private val sameTransition: (RecordingUiState, RecordingUiState) -> Boolean = RecordingUiState::sameTransition,
) {
    private var due = now() + intervalMs
    private var pending: RecordingUiState? = null
    private var trailing: Job? = null

    fun offer(next: RecordingUiState) {
        if (emit == null || !scope.isActive) return
        if (next == delivered) {
            discardPending()
            return
        }
        val time = now()
        if (time >= due || !sameTransition(delivered, next)) {
            discardPending()
            deliver(next, time)
            return
        }
        pending = next
        if (trailing == null) {
            trailing = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                delay(due - time)
                val latest = requireNotNull(pending)
                pending = null
                trailing = null
                deliver(latest, now())
            }
        }
    }

    private fun deliver(next: RecordingUiState, time: Long) {
        delivered = next
        due = time + intervalMs
        emit?.invoke(next)
    }

    fun close() {
        emit = null
        discardPending()
    }

    private fun discardPending() {
        trailing?.cancel()
        trailing = null
        pending = null
    }
}
