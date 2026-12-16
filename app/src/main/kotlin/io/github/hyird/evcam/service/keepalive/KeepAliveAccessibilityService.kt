package io.github.hyird.evcam.service.keepalive

import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent

/** Android owns this binding. Window identity is the only accessibility data the avoidance policy needs. */
class KeepAliveAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        connectedAt = SystemClock.elapsedRealtime()
        KeepAliveStarter.requestStart(this, "accessibility_connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || listener == null) return
        val packageName = event.packageName?.toString().orEmpty()
        val className = event.className?.toString().orEmpty()
        if (packageName.isEmpty() && className.isEmpty()) return
        val previous = currentWindow()
        lastWindow = ForegroundWindow(packageName, className, SystemClock.elapsedRealtime())
        if (packageName != previous?.packageName || className != previous.className) listener?.invoke()
    }

    override fun onInterrupt() = clearWindow()

    override fun onDestroy() {
        connectedAt = null
        clearWindow()
        super.onDestroy()
    }

    private fun clearWindow() {
        if (lastWindow == null) return
        lastWindow = null
        listener?.invoke()
    }

    companion object {
        @Volatile private var connectedAt: Long? = null
        private var listener: (() -> Unit)? = null
        @Volatile private var lastWindow: ForegroundWindow? = null

        val isConnected: Boolean get() = connectedAt != null

        internal fun setWindowListener(listener: (() -> Unit)?) {
            this.listener = listener
            if (listener == null) lastWindow = null
        }

        fun runningMinutes(): Long? = connectedAt?.let { (SystemClock.elapsedRealtime() - it) / 60_000L }
        fun currentWindow(): ForegroundWindow? = lastWindow?.takeIf {
            SystemClock.elapsedRealtime() - it.timestampMs <= 1_500L
        }
    }

    data class ForegroundWindow(val packageName: String, val className: String, val timestampMs: Long)
}
