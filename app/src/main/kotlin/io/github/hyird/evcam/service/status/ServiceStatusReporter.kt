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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Owned by the service's main looper. Foreground promotion is never deferred. */
internal class ServiceStatusReporter(service: CameraForegroundService, private val scope: CoroutineScope) {
    private val notifications = CameraNotificationHelper(service)
    private val toasts = ToastDebouncer(service)
    private var current = RecordingUiState(CameraStatus("相机服务启动中", notice = "相机服务启动中"))
    private var foreground: StatusDelivery? = null
    private var ui: StatusDelivery? = null
    private var closed = false

    fun startForeground() {
        if (closed || foreground != null) return
        notifications.startForeground(current)
        foreground = delivery(StatusBarContract.METRICS_INTERVAL_MS, notifications::update)
    }

    fun showToast(message: String) {
        if (!closed) toasts.show(message)
    }

    fun observe(listener: ((RecordingUiState) -> Unit)?) {
        if (closed) return
        ui?.close()
        ui = listener?.let { delivery(UI_INTERVAL_MS, it) }
        listener?.invoke(current)
    }

    fun updateIntent(wanted: Boolean, requested: Boolean) {
        val suspended = wanted && !requested
        if (!closed && (current.wanted != wanted || current.suspended != suspended)) {
            update(current.copy(wanted = wanted, suspended = suspended))
        }
    }

    fun publish(next: CameraSnapshot) {
        if (closed) return
        val camera = next.present()
        if (camera != current.camera) update(current.copy(camera = camera))
    }

    private fun delivery(intervalMs: Long, emit: (RecordingUiState) -> Unit) = StatusDelivery(
        scope, current, intervalMs, SystemClock::uptimeMillis, emit,
    )

    private fun update(next: RecordingUiState) {
        current = next
        foreground?.offer(next)
        ui?.offer(next)
    }

    fun close() {
        if (closed) return
        closed = true
        ui?.close()
        ui = null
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
        if (time >= due || !delivered.sameTransition(next)) {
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
