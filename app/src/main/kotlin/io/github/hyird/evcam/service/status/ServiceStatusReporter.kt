package io.github.hyird.evcam.service.status

import android.os.SystemClock
import io.github.hyird.evcam.domain.camera.CameraStatus
import io.github.hyird.evcam.media.camera.CameraSnapshot
import io.github.hyird.evcam.plugin.StatusBarContract
import io.github.hyird.evcam.service.CameraForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Owned by the service's main looper. Foreground promotion is never deferred. */
internal class ServiceStatusReporter(service: CameraForegroundService, private val scope: CoroutineScope) {
    private val notifications = CameraNotificationHelper(service)
    private val toasts = ToastDebouncer(service)
    private var current = RecordingUiState(CameraStatus("相机服务启动中", notice = "相机服务启动中"))
    private val uiFlow = MutableStateFlow(current)
    val uiState: StateFlow<RecordingUiState> = uiFlow.asStateFlow()

    private var foreground: StatusDelivery? = null
    private val ui: StatusDelivery = delivery(UI_INTERVAL_MS) { delivered -> uiFlow.value = delivered }
    private var closed = false

    fun startForeground() {
        if (closed || foreground != null) return
        notifications.startForeground(current)
        foreground = delivery(
            StatusBarContract.METRICS_INTERVAL_MS,
            RecordingUiState::sameNotificationTransition,
            notifications::update,
        )
    }

    fun showToast(message: String) {
        if (!closed) toasts.show(message)
    }

    fun updateIntent(wanted: Boolean, requested: Boolean) {
        val suspended = wanted && !requested
        if (!closed && (current.wanted != wanted || current.suspended != suspended)) {
            update(current.copy(wanted = wanted, suspended = suspended))
        }
    }

    fun updatePreviewPaused(paused: Boolean) {
        if (!closed && current.previewPaused != paused) {
            update(current.copy(previewPaused = paused))
        }
    }

    fun publish(next: CameraSnapshot) {
        if (closed) return
        val camera = next.present()
        val candidate = current.copy(
            camera = camera,
            previewSizeLabel = next.compositeSizeLabel,
            previewFrames = next.compositeFrames,
            previewFpsMilli = next.compositeFpsMilli,
        )
        if (candidate != current) update(candidate)
    }

    private fun delivery(
        intervalMs: Long,
        sameTransition: (RecordingUiState, RecordingUiState) -> Boolean = RecordingUiState::sameTransition,
        emit: (RecordingUiState) -> Unit,
    ) = StatusDelivery(
        scope, current, intervalMs, SystemClock::uptimeMillis, emit, sameTransition,
    )

    private fun update(next: RecordingUiState) {
        current = next
        foreground?.offer(next)
        ui.offer(next)
    }

    fun close() {
        if (closed) return
        closed = true
        ui.close()
        toasts.close()
        foreground?.close() ?: return
        foreground = null
        notifications.close()
    }

    private companion object { const val UI_INTERVAL_MS = 1_000L }
}

/** One trailing delivery per consumer. Replacing a listener starts with the latest sample. */
internal class StatusDelivery(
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
