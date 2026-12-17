package io.github.hyird.evcam.service.preview

import android.content.Context
import android.provider.Settings
import android.view.Surface
import io.github.hyird.evcam.media.camera.CameraEngine
import io.github.hyird.evcam.platform.settings.SettingsRepository
import io.github.hyird.evcam.ui.fisheye.FisheyePreviewOverlay

internal class FisheyePreviewController(
    private val context: Context,
    private val engine: CameraEngine,
    private val leases: PreviewLeaseManager<Surface>,
    private val isDisplayPowerOn: () -> Boolean,
    private val showToast: (String) -> Unit,
) {
    private var active: Window? = null

    fun show(index: Int) {
        if (!isDisplayPowerOn()) return showToast("屏幕关闭，无法打开鱼眼预览")
        if (!Settings.canDrawOverlays(context)) return showToast("鱼眼预览需要悬浮窗权限")
        if (leases.session != null) return showToast("补盲显示中，暂不打开鱼眼预览")
        val config = SettingsRepository.fisheyeConfig(context)
        engine.applyFisheyeSettings(config)
        val label = config.paramsForIndex(index).label
        val current = active
        if (current?.index == index) return current.view.show(label, index)
        hide()
        val events = leases.openFisheye(index) ?: return
        val window = Window(index, events)
        active = window
        window.view.show(label, index)
    }

    fun hide() {
        val window = active ?: return
        active = null
        leases.closeFisheye()
        window.view.hide()
    }

    private inner class Window(val index: Int, events: PreviewSurfaceEvents<Surface>) {
        private var surface: Surface? = null
        private var generation: AutoCloseable? = null
        val view = FisheyePreviewOverlay(
            context,
            attachPreview = { _, next ->
                surface = next
                generation = events.surfaceAvailable(next)
            },
            detachPreview = { _, previous ->
                if (surface === previous) {
                    generation?.close()
                    surface = null
                    generation = null
                }
            },
            onClose = { if (active === this) hide() },
        )
    }
}
