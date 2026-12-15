package io.github.hyird.evcam.service.preview

import android.content.Context
import android.util.Size
import android.view.Surface
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.SettingsRepository
import io.github.hyird.evcam.ui.blindspot.BlindSpotSecondaryDisplayOverlay
import kotlinx.coroutines.CoroutineScope

internal class BlindSpotController(
    context: Context,
    scope: CoroutineScope,
    isDisplayPowerOn: () -> Boolean,
    isUiVisible: () -> Boolean,
    shouldAvoidWindow: () -> Boolean,
    avoidanceTarget: () -> String?,
    previewIndexForSide: (String) -> Int?,
    previewDescription: (Int) -> String,
    attachPreview: (Int, Surface, BlindSpotCorrection) -> Unit,
    updatePrimaryCorrection: (Int, BlindSpotCorrection) -> Unit,
    detachPreview: (Int, Surface) -> Unit,
    previewInputSize: (Int) -> Size?,
    renderedFrames: (Int) -> Long,
    hideFisheyePreview: () -> Unit,
    hideUi: () -> Unit,
    showToast: (String) -> Unit,
    private val attachSecondaryPreview: (Int, Surface, Int, BlindSpotCorrection) -> Boolean,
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
        correctionForSide = { side -> config.previewCorrectionFor(side) },
        previewIndexForSide = previewIndexForSide,
        previewDescription = previewDescription,
        attachPreview = attachPreview,
        updatePrimaryCorrection = updatePrimaryCorrection,
        detachPreview = detachPreview,
        previewInputSize = previewInputSize,
        renderedFrames = renderedFrames,
        hideFisheyePreview = hideFisheyePreview,
        hideUi = hideUi,
        showToast = showToast,
        onSecondaryTargetChanged = ::syncSecondaryDisplay,
        hideDelayMs = { config.hideDelayMs },
    )

    val activeCameraIndex: Int
        get() = maxOf(windowCoordinator.activeCameraIndex, secondaryCameraIndex)

    fun onTurnSignal(side: String, on: Boolean) = windowCoordinator.handleTurnSignal(side, on)

    fun updateConfig(next: SettingsSnapshot.BlindSpot) {
        val old = config
        config = next
        if ((old.enabled && !next.enabled) || old.turnSignalPropId != next.turnSignalPropId) {
            hide()
            return
        }
        val side = displayedSide ?: windowCoordinator.currentSide ?: return
        val correction = next.previewCorrectionFor(side)
        windowCoordinator.updateWindow(side, correction)
        val index = windowCoordinator.activeCameraIndex.takeIf { it >= 0 } ?: secondaryCameraIndex
        if (index >= 0) {
            syncSecondaryDisplay(side, index)
        }
    }

    fun showPreview(side: String) {
        windowCoordinator.showPreview(side)
    }

    fun dismissSession(sessionId: Long) {
        windowCoordinator.dismissSession(sessionId)
    }

    fun hide() {
        windowCoordinator.hide()
    }

    private fun syncSecondaryDisplay(side: String?, cameraIndex: Int) {
        if (side == null || cameraIndex < 0) {
            hideSecondaryDisplay()
            return
        }
        val sd = config.secondaryDisplay
        displayedSide = side
        if (!sd.enabled || sd.displayId < 0) {
            hideSecondaryDisplay()
            return
        }
        val correction = config.previewCorrectionFor(side)
        // Hot-switch camera slot and layout in place without destroying the secondary SurfaceView.
        if (secondaryOverlay.updateLayout(sd)) {
            val activeSurface = secondaryOverlay.currentSurface
            if (activeSurface != null && activeSurface.isValid) {
                if (secondaryCameraIndex != cameraIndex) {
                    if (secondaryCameraIndex >= 0 && !detachSecondaryPreview(secondaryCameraIndex)) {
                        AppLog.w(TAG, "secondary preview detach failed index=$secondaryCameraIndex")
                    }
                    if (attachSecondaryPreview(cameraIndex, activeSurface, sd.rotation, correction)) {
                        secondaryCameraIndex = cameraIndex
                        appliedSecondaryCorrection = correction
                    } else {
                        secondaryCameraIndex = -1
                        appliedSecondaryCorrection = null
                    }
                } else {
                    applySecondaryCorrection(cameraIndex, correction)
                }
            }
            return
        }

        secondaryOverlay.show(
            config = sd,
            onSurfaceReady = { surface, rotation ->
                val activeSide = displayedSide ?: side
                val currentCorrection = config.previewCorrectionFor(activeSide)
                if (secondaryCameraIndex >= 0 && secondaryCameraIndex != cameraIndex &&
                    !detachSecondaryPreview(secondaryCameraIndex)
                ) {
                    AppLog.w(TAG, "secondary preview detach failed index=$secondaryCameraIndex")
                }
                if (attachSecondaryPreview(cameraIndex, surface, rotation, currentCorrection)) {
                    secondaryCameraIndex = cameraIndex
                    appliedSecondaryCorrection = currentCorrection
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
