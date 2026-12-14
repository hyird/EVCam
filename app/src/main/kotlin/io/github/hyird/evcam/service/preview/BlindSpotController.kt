package io.github.hyird.evcam.service.preview

import android.content.Context
import android.util.Size
import android.view.Surface
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.BlindSpotSettings
import io.github.hyird.evcam.platform.settings.SettingsRepository
import io.github.hyird.evcam.ui.blindspot.BlindSpotSecondaryDisplayOverlay
import kotlinx.coroutines.CoroutineScope

internal class BlindSpotController(
    private val context: Context,
    scope: CoroutineScope,
    isDisplayPowerOn: () -> Boolean,
    isUiVisible: () -> Boolean,
    shouldAvoidWindow: () -> Boolean,
    avoidanceTarget: () -> String?,
    previewIndexForSide: (String) -> Int?,
    previewDescription: (Int) -> String,
    attachPreview: (Int, Surface) -> Unit,
    detachPreview: (Int, Surface) -> Unit,
    previewInputSize: (Int) -> Size?,
    renderedFrames: (Int) -> Long,
    hideFisheyePreview: () -> Unit,
    hideUi: () -> Unit,
    showToast: (String) -> Unit,
    private val attachSecondaryPreview: (Int, Surface, Int) -> Boolean,
    private val detachSecondaryPreview: (Int) -> Boolean,
    private val setSecondaryPreviewCorrection: (Int, BlindSpotCorrection) -> Boolean,
) {
    var config: SettingsSnapshot.BlindSpot = SettingsRepository.blindSpotConfig(context)
        private set
    private val secondaryOverlay = BlindSpotSecondaryDisplayOverlay(context.applicationContext)
    private var secondaryCameraIndex: Int = -1
    private var displayedSide: String? = null
    private var appliedSecondaryCorrection: BlindSpotCorrection? = null
    private val windowCoordinator = BlindSpotWindowCoordinator(
        context = context,
        scope = scope,
        isDisplayPowerOn = isDisplayPowerOn,
        isUiVisible = isUiVisible,
        shouldAvoidWindow = shouldAvoidWindow,
        avoidanceTarget = avoidanceTarget,
        windowMode = { config.windowMode },
        previewIndexForSide = previewIndexForSide,
        previewDescription = previewDescription,
        attachPreview = attachPreview,
        detachPreview = detachPreview,
        previewInputSize = previewInputSize,
        renderedFrames = renderedFrames,
        hideFisheyePreview = hideFisheyePreview,
        hideUi = hideUi,
        showToast = showToast,
        showSecondaryOverlay = { side -> showSecondaryDisplay(side) },
        hideSecondaryOverlay = { hideSecondaryDisplay() },
        hideDelayMs = { config.hideDelayMs },
    )

    val activeCameraIndex: Int
        get() = windowCoordinator.activeCameraIndex

    fun onTurnSignal(side: String, on: Boolean) = windowCoordinator.handleTurnSignal(side, on)

    fun updateConfig(next: SettingsSnapshot.BlindSpot) {
        val old = config
        config = next
        if ((old.enabled && !next.enabled) || old.turnSignalPropId != next.turnSignalPropId) {
            hide()
            return
        }
        val side = displayedSide ?: return
        // Per-side values live outside the signal snapshot and can change even if old == next.
        val correction = BlindSpotSettings.previewCorrection(context, side)
        windowCoordinator.updateWindow(side, correction)
        if (old.secondaryDisplay != next.secondaryDisplay) showSecondaryDisplay(side)
        if (secondaryCameraIndex >= 0) applySecondaryCorrection(secondaryCameraIndex, correction)
    }

    fun showPreview(side: String) {
        windowCoordinator.showPreview(side)
    }

    fun hide() {
        windowCoordinator.hide()
    }

    private fun showSecondaryDisplay(side: String) {
        val sd = config.secondaryDisplay
        val cameraIndex = windowCoordinator.activeCameraIndex
        if (cameraIndex < 0) return
        displayedSide = side
        if (!sd.enabled || sd.displayId < 0) {
            secondaryOverlay.hide()
            return
        }
        if (secondaryOverlay.updateLayout(sd)) return
        secondaryOverlay.show(
            config = sd,
            onSurfaceReady = { surface, rotation ->
                if (attachSecondaryPreview(cameraIndex, surface, rotation)) {
                    secondaryCameraIndex = cameraIndex
                    applySecondaryCorrection(cameraIndex, BlindSpotSettings.previewCorrection(context, side))
                } else {
                    AppLog.w(TAG, "secondary preview attach failed index=$cameraIndex rotation=$rotation")
                }
            },
            onSurfaceDestroyed = {
                if (secondaryCameraIndex >= 0) {
                    if (!detachSecondaryPreview(secondaryCameraIndex)) {
                        AppLog.w(TAG, "secondary preview detach failed index=$secondaryCameraIndex")
                    }
                    secondaryCameraIndex = -1
                    appliedSecondaryCorrection = null
                }
            },
        )
    }

    private fun hideSecondaryDisplay() {
        displayedSide = null
        secondaryOverlay.hide()
    }

    private fun applySecondaryCorrection(index: Int, correction: BlindSpotCorrection) {
        if (appliedSecondaryCorrection == correction) return
        if (setSecondaryPreviewCorrection(index, correction)) {
            appliedSecondaryCorrection = correction
        } else {
            AppLog.w(TAG, "secondary preview correction failed index=$index")
        }
    }

    private companion object {
        private const val TAG = "CameraService"
    }
}
