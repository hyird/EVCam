package io.github.hyird.evcam.service.preview

import android.content.Context
import android.provider.Settings
import io.github.hyird.evcam.media.camera.CameraEngine
import io.github.hyird.evcam.platform.settings.SettingsRepository
import io.github.hyird.evcam.service.preview.PreviewLeaseManager.Owner.FISHEYE
import io.github.hyird.evcam.ui.fisheye.FisheyePreviewOverlay

internal class FisheyePreviewController(
    private val context: Context,
    private val engine: CameraEngine,
    private val leases: PreviewLeaseManager,
    private val isDisplayPowerOn: () -> Boolean,
    private val isBlindSpotActive: () -> Boolean,
    private val showToast: (String) -> Unit,
) {
    private var overlay: FisheyePreviewOverlay? = null

    fun show(index: Int) {
        if (!isDisplayPowerOn()) return showToast("屏幕关闭，无法打开鱼眼预览")
        if (!Settings.canDrawOverlays(context)) return showToast("鱼眼预览需要悬浮窗权限")
        if (isBlindSpotActive() || leases.hasBlindSpot()) return showToast("补盲显示中，暂不打开鱼眼预览")
        val config = SettingsRepository.fisheyeConfig(context)
        engine.applyFisheyeSettings(config)
        val view = overlay ?: FisheyePreviewOverlay(
            context,
            attachPreview = { slot, surface -> leases.attach(slot, surface, FISHEYE) },
            detachPreview = leases::detach,
            onClose = ::hide,
        ).also { overlay = it }
        view.show(config.paramsForIndex(index).label, index)
    }

    fun hide() {
        overlay?.hide()
    }
}
