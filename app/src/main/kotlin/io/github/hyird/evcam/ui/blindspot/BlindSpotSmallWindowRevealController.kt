package io.github.hyird.evcam.ui.blindspot

import android.view.Window
import io.github.hyird.evcam.platform.log.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class BlindSpotSmallWindowRevealController(
    private val window: Window,
    private val isClosed: () -> Boolean,
    private val currentTarget: () -> BlindSpotSmallWindowTarget,
    private val afterReveal: (String) -> Unit,
) {
    var revealed: Boolean = false
        private set

    private var fallback: Job? = null

    fun scheduleFallback(scope: CoroutineScope) {
        if (revealed) return
        fallback?.cancel()
        fallback = scope.launch {
            delay(REVEAL_FALLBACK_MS)
            fallback = null
            reveal("timeout")
        }
    }

    fun resetAndHide() {
        markFrameLost()
        window.attributes = window.attributes.apply { alpha = 0f }
    }

    fun markFrameLost() {
        fallback?.cancel()
        fallback = null
        revealed = false
    }

    fun reveal(reason: String) {
        if (isClosed() || (revealed && window.attributes.alpha == 1f)) return
        fallback?.cancel()
        fallback = null
        revealed = true
        window.attributes = window.attributes.apply { alpha = 1f }
        afterReveal(reason)
        val target = currentTarget()
        AppLog.i(TAG, "reveal small window reason=$reason side=${target.side} index=${target.cameraIndex}")
    }

    private companion object {
        private const val TAG = "BlindSpotSmallWindow"
        private const val REVEAL_FALLBACK_MS = 2_000L
    }
}
