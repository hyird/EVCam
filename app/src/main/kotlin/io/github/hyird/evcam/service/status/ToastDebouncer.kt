package io.github.hyird.evcam.service.status

import android.content.Context
import android.os.SystemClock
import android.widget.Toast

internal class ToastDebouncer(
    private val context: Context,
) {
    private var lastToastText: String? = null
    private var lastToastMs = 0L
    private var active: Toast? = null

    fun show(message: String) {
        val now = SystemClock.elapsedRealtime()
        if (message == lastToastText && now - lastToastMs < TOAST_DEBOUNCE_MS) return
        lastToastText = message
        lastToastMs = now
        active?.cancel()
        active = Toast.makeText(context.applicationContext, message, Toast.LENGTH_SHORT).also { it.show() }
    }

    fun close() {
        active?.cancel()
        active = null
    }

    private companion object {
        private const val TOAST_DEBOUNCE_MS = 5_000L
    }
}
