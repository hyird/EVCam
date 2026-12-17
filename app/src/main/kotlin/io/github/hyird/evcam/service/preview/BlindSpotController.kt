package io.github.hyird.evcam.service.preview

import android.content.Context
import android.view.Surface
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.media.camera.CameraEngine
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.SettingsRepository
import io.github.hyird.evcam.service.status.UiVisibilityOrchestrator
import kotlinx.coroutines.CoroutineScope

internal class BlindSpotController(
    context: Context,
    scope: CoroutineScope,
    private val engine: CameraEngine,
    private val leases: PreviewLeaseManager<Surface>,
    private val ui: UiVisibilityOrchestrator,
    private val fisheye: FisheyePreviewController,
    private val isDisplayPowerOn: () -> Boolean,
    private val shouldAvoidWindow: () -> Boolean,
    private val avoidanceTarget: () -> String?,
    showToast: (String) -> Unit,
) {
    private var config = SettingsRepository.blindSpotConfig(context)
    private val requests = BlindSpotRequests(scope, ::display)
    private val windows = BlindSpotWindowCoordinator(context, scope, engine, leases, requests::hide, showToast)

    fun onTurnSignal(side: String, on: Boolean) {
        if (!on) return requests.turnOff(side, config.hideDelayMs)
        if (!config.enabled || !canShow()) return
        val waitForUi = ui.isVisible
        if (waitForUi) ui.hideForAvoidance()
        requests.turnOn(side, waitForUi)
    }

    fun updateConfig(next: SettingsSnapshot.BlindSpot) {
        val old = config
        config = next
        if ((old.enabled && !next.enabled) || old.turnSignalPropId != next.turnSignalPropId) return hide()
        val current = leases.session ?: return
        display(current.side, refresh = old.windowMode != next.windowMode)
    }

    fun showPreview(side: String) = requests.preview(side)
    fun hidePreview() = requests.hidePreview()
    fun hide() = requests.hide()

    fun openSmallWindow(request: BlindSpotWindowRequest): BlindSpotWindow<Surface>? =
        leases.openPrimary(request, floating = false, dismiss = requests::hide)

    private fun canShow(): Boolean {
        if (!isDisplayPowerOn()) return false
        if (!shouldAvoidWindow()) return true
        AppLog.i(TAG, "blind spot blocked by avoidance target=${avoidanceTarget()}")
        return false
    }

    private fun display(side: String?, refresh: Boolean = true) {
        if (side == null) return windows.render(null)
        if (!canShow()) return hide()
        val index = engine.previewIndexForPosition(side) ?: return hide()
        val previous = leases.session
        val sessionId = if (refresh || previous == null) nextBlindSpotId() else previous.sessionId
        val floating = config.windowMode == SettingsSnapshot.WINDOW_MODE_FLOATING_OVERLAY
        val session = BlindSpotSession(
            windowId = if (previous?.floating == floating) previous.windowId else sessionId,
            sessionId = sessionId,
            side = side,
            cameraIndex = index,
            correction = config.previewCorrectionFor(side),
            floating = floating,
            secondary = config.secondaryDisplay.takeIf { it.enabled && it.displayId >= 0 },
        )
        if (session == previous) return
        if (previous == null) fisheye.hide()
        windows.render(session)
    }

    private companion object {
        const val TAG = "CameraService"
    }
}
