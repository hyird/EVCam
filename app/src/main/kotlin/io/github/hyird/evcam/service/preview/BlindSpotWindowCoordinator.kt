package io.github.hyird.evcam.service.preview

import android.content.ActivityNotFoundException
import android.content.Context
import android.provider.Settings
import android.view.Surface
import io.github.hyird.evcam.media.camera.CameraEngine
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.ui.blindspot.BlindSpotOverlay
import io.github.hyird.evcam.ui.blindspot.BlindSpotSecondaryDisplayOverlay
import io.github.hyird.evcam.ui.blindspot.BlindSpotSmallWindowActivity
import kotlinx.coroutines.CoroutineScope

/** Reconcile physical windows after changing the leases. Android may deliver Surface callbacks
 * synchronously during add, resize or removal; none of those callbacks selects a lens. */
internal class BlindSpotWindowCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val engine: CameraEngine,
    private val leases: PreviewLeaseManager<Surface>,
    private val dismiss: () -> Unit,
    private val showToast: (String) -> Unit,
) {
    private var overlay: BlindSpotOverlay? = null
    private val secondary = BlindSpotSecondaryDisplayOverlay(context.applicationContext)

    fun render(next: BlindSpotSession?) {
        val previous = leases.session
        leases.present(next)
        if (next?.floating != true) {
            overlay?.hide()
            overlay = null
        }
        val display = next?.secondary
        if (display == null) {
            secondary.hide()
        } else if (!secondary.updateLayout(display)) {
            secondary.show(display, leases.openSecondary())
        }
        if (next == null) return
        if (next.floating) {
            if (!Settings.canDrawOverlays(context)) {
                overlay?.hide()
                overlay = null
                showToast("补盲悬浮窗需要悬浮窗权限")
                if (!secondary.isShowing) dismiss()
                return
            }
            val view = overlay ?: BlindSpotOverlay(
                context, scope,
                checkNotNull(leases.openPrimary(BlindSpotWindowRequest(next.windowId), floating = true, dismiss = dismiss)),
                engine::previewInputSize, engine::previewRenderedFrames,
            ).also { overlay = it }
            if (!view.show(next) && !secondary.isShowing) dismiss()
        } else if (previous?.sessionId != next.sessionId) {
            try {
                BlindSpotSmallWindowActivity.show(context, next.windowId)
            } catch (error: RuntimeException) {
                if (error !is SecurityException && error !is ActivityNotFoundException) throw error
                AppLog.w("CameraService", "cannot start blind spot small window", error)
                if (!secondary.isShowing) dismiss()
            }
        }
    }
}
