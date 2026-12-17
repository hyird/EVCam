package io.github.hyird.evcam.ui.blindspot

import android.content.Context
import android.graphics.SurfaceTexture
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.core.view.doOnAttach
import androidx.core.view.doOnDetach
import io.github.hyird.evcam.service.preview.BlindSpotSession
import io.github.hyird.evcam.service.preview.BlindSpotWindow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

internal class BlindSpotOverlay(
    context: Context,
    private val parentScope: CoroutineScope,
    private val window: BlindSpotWindow<Surface>,
    previewInputSize: (Int) -> Size?,
    renderedFrames: (Int) -> Long,
) : TextureView.SurfaceTextureListener {
    private val factory = BlindSpotOverlayViewFactory(context, BlindSpotOverlayStyle(context))
    private val preview = BlindSpotPreviewSurfaceController(window, previewInputSize)
    private val metrics = BlindSpotOverlayMetrics(renderedFrames)
    private var views: BlindSpotOverlayViews? = null
    private var surfaceScope: CoroutineScope? = null
    private val layout = BlindSpotWindowLayoutController(
        context, context.getSystemService(Context.WINDOW_SERVICE) as WindowManager, { surfaceScope }, ::updateMetricsText,
    )
    private var side = checkNotNull(window.target.value).side
    private val gestures = BlindSpotOverlayGestureController(
        windowLayout = layout,
        rootView = { views?.root },
        resizeButtonView = { views?.resizeButtonView },
        currentSide = { side },
        shouldHandleRootTouch = ::shouldHandleRootTouch,
    )

    fun show(target: BlindSpotSession): Boolean {
        val previous = side
        side = target.side
        val sessionId = target.sessionId
        val current = views
        if (current != null) {
            current.closeButtonView.setOnClickListener { window.dismiss(sessionId) }
            if (previous != side) {
                gestures.reset()
                layout.clear()
                layout.createParams(side)
                layout.updateNow(current.root)
                metrics.reset(layout.currentParams, current.metricsView)
                animateSideSwitch(current.textureView)
            }
            return true
        }
        val created = factory.create(
            rootTouchListener = gestures.rootDragTouchListener,
            dragHandleTouchListener = gestures.dragHandleTouchListener,
            resizeTouchListener = gestures::createResizeTouchListener,
            closeAction = { window.dismiss(sessionId) },
            surfaceTextureListener = this,
        )
        views = created
        layout.createParams(side)
        if (!layout.addView(created.root)) {
            created.textureView.surfaceTextureListener = null
            detachSurface()
            views = null
            layout.clear()
            return false
        }
        created.root.doOnAttach { root ->
            root.doOnDetach { if (views === created) detachSurface() }
        }
        created.textureView.surfaceTexture?.let(::attachSurface)
        return true
    }

    fun hide() {
        val old = views ?: return
        views = null
        old.textureView.surfaceTextureListener = null
        old.textureView.animate().cancel()
        detachSurface()
        layout.removeView(old.root)
        layout.clear()
        gestures.reset()
    }

    private fun attachSurface(texture: SurfaceTexture) {
        val current = views ?: return
        if (!current.textureView.isAttachedToWindow || current.textureView.surfaceTexture !== texture) return
        if (preview.texture === texture) return
        detachSurface()
        preview.attach(texture)
        if (preview.texture !== texture) return
        metrics.reset(layout.currentParams, current.metricsView)
        val parentJob = parentScope.coroutineContext[Job]
        surfaceScope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentJob)).also { scope ->
            scope.launch { metrics.samplePeriodically(::updateMetricsText) }
        }
    }

    private fun detachSurface() {
        surfaceScope?.cancel()
        surfaceScope = null
        preview.detach()
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) = attachSurface(surface)
    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        if (preview.texture === surface) metrics.onFrameDisplayed()
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        if (preview.texture === surface) detachSurface()
        return true
    }

    private fun animateSideSwitch(texture: TextureView) {
        val direction = if (side == "right") 1f else -1f
        texture.animate().cancel()
        texture.alpha = 0.35f
        texture.translationX = (layout.currentParams?.width ?: texture.width) * 0.18f * direction
        texture.animate().alpha(1f).translationX(0f).setDuration(180L).start()
    }

    private fun updateMetricsText() {
        val target = window.target.value ?: return
        metrics.updateText(layout.currentParams, target.cameraIndex, views?.metricsView)
    }

    private fun shouldHandleRootTouch(x: Float, y: Float): Boolean {
        val current = views ?: return false
        return BlindSpotOverlayHitTester.isOutsideControls(
            x, y, current.closeButtonView, current.resizeButtonView, current.dragHandleView,
            current.metricsView, current.resizeCornerView,
        )
    }
}
