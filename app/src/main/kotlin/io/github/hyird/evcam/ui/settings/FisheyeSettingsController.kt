package io.github.hyird.evcam.ui.settings

import io.github.hyird.evcam.domain.camera.CAMERA_SLOT_COUNT
import io.github.hyird.evcam.domain.settings.FisheyeParams
import io.github.hyird.evcam.domain.settings.SettingsCategory
import io.github.hyird.evcam.platform.settings.FisheyeSettings
import io.github.hyird.evcam.service.CameraServiceCommands

internal class FisheyeSettingsController(
    private val activity: SettingsActivity,
) {
    val previewIndices: IntRange = 0 until CAMERA_SLOT_COUNT
    val blindSpotIndices: IntArray = intArrayOf(LEFT_INDEX, RIGHT_INDEX)

    fun isPreviewEnabled(): Boolean = FisheyeSettings.isEnabled(activity)

    fun isBlindSpotEnabled(): Boolean = FisheyeSettings.isBlindSpotEnabled(activity)

    fun setPreviewEnabled(enabled: Boolean) {
        FisheyeSettings.setEnabled(activity, enabled)
        refreshFisheye()
    }

    fun setBlindSpotEnabled(enabled: Boolean) {
        FisheyeSettings.setBlindSpotEnabled(activity, enabled)
        refreshFisheye()
    }

    fun previewParams(index: Int): FisheyeParams = FisheyeSettings.paramsForIndex(activity, index)

    fun blindSpotParams(index: Int): FisheyeParams = FisheyeSettings.blindSpotParamsForIndex(activity, index)

    fun savePreviewParams(index: Int, params: FisheyeParams) {
        FisheyeSettings.setParams(activity, index, params)
        refreshFisheye()
    }

    fun saveBlindSpotParams(index: Int, params: FisheyeParams) {
        FisheyeSettings.setBlindSpotParams(activity, index, params)
        refreshFisheye()
    }

    fun resetPreviewParams() {
        FisheyeSettings.resetAllParams(activity)
        refreshFisheye()
    }

    fun importPreviewAvm960Params() {
        FisheyeSettings.applyAvm960Params(activity)
        refreshFisheye()
    }

    fun resetBlindSpotParams() {
        FisheyeSettings.resetBlindSpotParams(activity)
        refreshFisheye()
    }

    fun importBlindSpotAvm960Params() {
        FisheyeSettings.applyBlindSpotAvm960Params(activity)
        refreshFisheye()
    }

    fun showPreview(index: Int) {
        CameraServiceCommands.showFisheyePreview(activity, index)
    }

    fun showBlindSpotPreview(index: Int) {
        CameraServiceCommands.showBlindSpotPreview(activity, blindSpotSideForIndex(index))
    }

    fun previewSubtitle(): String {
        return "调整后，主预览和录像从下一帧起应用鱼眼矫正。\n" +
            FisheyeParams.summary(FisheyeSettings.previewParams(activity))
    }

    fun blindSpotSubtitle(): String {
        val enabled = if (isBlindSpotEnabled()) "开" else "关"
        return "补盲画面先做鱼眼矫正，再做画面矫正。调整后从下一帧起同步到副屏。\n" +
            "$enabled；${FisheyeParams.summary(FisheyeSettings.blindSpotParams(activity))}"
    }

    private fun refreshFisheye() {
        CameraServiceCommands.notifySettingsChanged(activity, SettingsCategory.FISHEYE)
    }

    private fun blindSpotSideForIndex(index: Int): String = if (index == RIGHT_INDEX) "right" else "left"

    private companion object {
        private const val LEFT_INDEX = 2
        private const val RIGHT_INDEX = 3
    }
}
