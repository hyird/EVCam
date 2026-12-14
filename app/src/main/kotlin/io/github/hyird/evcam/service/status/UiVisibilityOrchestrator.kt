package io.github.hyird.evcam.service.status

import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.service.CameraForegroundService
import io.github.hyird.evcam.ui.main.MainActivityLauncher

internal class UiVisibilityOrchestrator(
    private val service: CameraForegroundService,
    private val onVisibilityChanged: (Boolean) -> Unit,
) {
    var isVisible: Boolean = false
        private set

    private var hideListener: (() -> Unit)? = null

    fun setVisible(visible: Boolean, listener: (() -> Unit)? = null) {
        isVisible = visible
        hideListener = if (visible) listener else null
        AppLog.d(TAG, "uiVisible=$isVisible")
        onVisibilityChanged(visible)
    }

    fun showFromCustomKey() {
        showUi("custom key")
    }

    fun hideForAvoidance() {
        if (isVisible && hideListener != null) {
            hideListener?.invoke()
            return
        }
        AppLog.w(TAG, "avoidance hide UI skipped: ui callback unavailable")
    }

    fun restoreFromAvoidance() {
        showUi("avoidance restore")
    }

    private fun showUi(reason: String) {
        runCatching { MainActivityLauncher.start(service, TAG) }
            .onFailure { AppLog.e(TAG, "$reason UI failed", it) }
    }

    private companion object {
        private const val TAG = "CameraService"
    }
}
