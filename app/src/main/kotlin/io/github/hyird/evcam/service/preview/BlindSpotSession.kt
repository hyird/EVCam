package io.github.hyird.evcam.service.preview

import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.domain.settings.SettingsSnapshot.SecondaryDisplay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

// Intents outlive service instances; creation order also fences out-of-order Binder connections.
private val identity = AtomicLong(System.nanoTime())
internal fun nextBlindSpotId(): Long = identity.incrementAndGet()

class BlindSpotWindowRequest internal constructor(internal val windowId: Long) {
    internal val order = nextBlindSpotId()
}

/** The service is the only writer of lens, correction and display placement. */
data class BlindSpotSession(
    // A launch can still be pending when the side changes. The window remains valid but a
    // dismissal captured before the switch must not close the new session.
    val windowId: Long,
    val sessionId: Long,
    val side: String,
    val cameraIndex: Int,
    val correction: BlindSpotCorrection,
    val floating: Boolean,
    val secondary: SecondaryDisplay?,
)

/** Closing a Surface generation never closes its window or releases a framework Surface. */
fun interface PreviewSurfaceEvents<in S> {
    fun surfaceAvailable(surface: S): AutoCloseable?
}

/** Per physical window, not process-global. A retired owner can never observe a later session. */
class BlindSpotWindow<S> internal constructor(
    internal val request: BlindSpotWindowRequest,
    initial: BlindSpotSession,
    events: PreviewSurfaceEvents<S>,
    private val onDismiss: () -> Unit,
) : PreviewSurfaceEvents<S> by events {
    private val state = MutableStateFlow<BlindSpotSession?>(initial)
    val target = state.asStateFlow()

    internal fun publish(next: BlindSpotSession?) {
        state.value = next
    }

    fun dismiss(sessionId: Long) {
        if (state.value?.sessionId == sessionId) onDismiss()
    }
}

/** Only a matching turn-off may cancel a pending turn-on. Settings owns only manual requests. */
internal class BlindSpotRequests(
    private val scope: CoroutineScope,
    private val display: (String?) -> Unit,
) {
    private var pending: Job? = null
    private var signal: String? = null
    private var visible = false

    fun preview(side: String) {
        pending?.cancel()
        pending = null
        signal = null
        visible = true
        display(side)
    }

    fun hidePreview() {
        if (signal == null) hide()
    }

    fun turnOn(side: String, waitForUi: Boolean) {
        pending?.cancel()
        if (signal == side && visible) {
            pending = null
            return
        }
        signal = side
        if (waitForUi) {
            if (visible) display(null)
            visible = false
            pending = scope.launch {
                delay(SHOW_AFTER_UI_HIDE_MS)
                pending = null
                visible = true
                display(side)
            }
        } else {
            pending = null
            visible = true
            display(side)
        }
    }

    fun turnOff(side: String, delayMs: Long) {
        if (signal != side) return
        if (!visible) return hide()
        pending?.cancel()
        pending = scope.launch {
            delay(delayMs)
            pending = null
            hide()
        }
    }

    fun hide() {
        pending?.cancel()
        pending = null
        signal = null
        if (!visible) return
        visible = false
        display(null)
    }

    private companion object {
        const val SHOW_AFTER_UI_HIDE_MS = 300L
    }
}
