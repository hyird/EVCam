package io.github.hyird.evcam.ui.blindspot

import android.content.Context
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.doOnAttach
import androidx.core.view.doOnDetach
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.platform.log.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class BlindSpotOverlay(
    private val context: Context,
    private val parentScope: CoroutineScope,
    private val attachPreview: (Int, Surface, BlindSpotCorrection) -> Unit,
    private val updateCorrectionInEngine: (Int, BlindSpotCorrection) -> Unit,
    private val detachPreview: (Int, Surface) -> Unit,
    private val previewInputSize: (Int) -> Size?,
    private val renderedFrames: (Int) -> Long,
    private val onClose: (() -> Unit)? = null,
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val overlayStyle = BlindSpotOverlayStyle(context)
    private val overlayViewFactory = BlindSpotOverlayViewFactory(context, overlayStyle)
    private var correction = BlindSpotCorrection()
    private val previewSurfaceController = BlindSpotPreviewSurfaceController(
        attachPreview = { index, surface -> attachPreview(index, surface, correction) },
        detachPreview = detachPreview,
        previewInputSize = previewInputSize,
    )
    private var previewTexture: SurfaceTexture? = null
    private var surfaceScope: CoroutineScope? = null
    private val windowLayout = BlindSpotWindowLayoutController(context, windowManager, { surfaceScope }) {
        updateMetricsText()
    }
    private val gestureController = BlindSpotOverlayGestureController(
        windowLayout = windowLayout,
        rootView = { root },
        resizeButtonView = { resizeButtonView },
        currentSide = { currentSide },
        shouldHandleRootTouch = ::shouldHandleRootTouch,
        onPreviewTransformNeeded = {},
    )
    private var root: FrameLayout? = null
    private var textureView: TextureView? = null
    private var cameraIndex: Int = -1
    private var dragHandleView: View? = null
    private var closeButtonView: View? = null
    private var resizeButtonView: View? = null
    private var resizeCornerView: View? = null
    private var metricsView: TextView? = null
    private var currentSide: String = "left"
    private val overlayMetrics = BlindSpotOverlayMetrics(renderedFrames)

    private fun attachSurface(surface: SurfaceTexture) {
        val texture = textureView ?: return
        if (!texture.isAttachedToWindow || texture.surfaceTexture !== surface) return
        if (previewTexture === surface && previewSurfaceController.isAttached(cameraIndex)) return
        detachSurface()
        previewTexture = surface
        previewSurfaceController.attach(cameraIndex, surface)
        resetMetricsCounter()
        val parentJob = parentScope.coroutineContext[Job]
        surfaceScope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentJob)).also { scope ->
            scope.launch { overlayMetrics.samplePeriodically { updateMetricsText() } }
        }
    }

    private fun detachSurface() {
        surfaceScope?.cancel()
        surfaceScope = null
        previewTexture = null
        previewSurfaceController.detach()
    }

    fun show(side: String, index: Int, nextCorrection: BlindSpotCorrection) {
        val startedMs = SystemClock.elapsedRealtime()
        correction = nextCorrection
        if (root != null) {
            val previousSide = currentSide
            currentSide = side
            if (cameraIndex == index && previewSurfaceController.isAttached(index)) {
                updateCorrectionInEngine(index, correction)
                return
            }
            cameraIndex = index
            textureView?.surfaceTexture?.let(::attachSurface)
            animateSideSwitch(previousSide, side)
            AppLog.perf("BlindSpotPerf", "switchOverlay", SystemClock.elapsedRealtime() - startedMs, "side=$side index=$index previousSide=$previousSide")
            return
        }
        hide()
        currentSide = side
        cameraIndex = index
        val overlayViews = overlayViewFactory.create(
            rootTouchListener = gestureController.rootDragTouchListener,
            dragHandleTouchListener = gestureController.dragHandleTouchListener,
            resizeTouchListener = { gestureController.createResizeTouchListener() },
            closeAction = { hideFromCloseButton() },
            surfaceTextureListener = surfaceTextureListener(),
        )
        textureView = overlayViews.textureView
        root = overlayViews.root
        dragHandleView = overlayViews.dragHandleView
        closeButtonView = overlayViews.closeButtonView
        resizeButtonView = overlayViews.resizeButtonView
        resizeCornerView = overlayViews.resizeCornerView
        metricsView = overlayViews.metricsView
        windowLayout.createParams(currentSide)
        if (!windowLayout.addView(overlayViews.root)) {
            overlayViews.textureView.surfaceTextureListener = null
            detachSurface()
            root = null
            textureView = null
            windowLayout.clear()
            cameraIndex = -1
            return
        }
        overlayViews.root.doOnAttach { attached ->
            attached.doOnDetach { view ->
                if (root === view) detachSurface()
            }
        }
        overlayViews.textureView.surfaceTexture?.let(::attachSurface)
        AppLog.perf("BlindSpotPerf", "showOverlay", SystemClock.elapsedRealtime() - startedMs, "side=$side index=$index")
    }

    internal fun updateCorrection(side: String, next: BlindSpotCorrection) {
        if (side != currentSide || correction == next) return
        correction = next
        if (cameraIndex >= 0 && previewSurfaceController.isAttached(cameraIndex)) {
            updateCorrectionInEngine(cameraIndex, next)
        }
    }

    fun hide() {
        val oldRoot = root ?: return
        textureView?.surfaceTextureListener = null
        detachSurface()
        windowLayout.removeView(oldRoot)
        root = null
        textureView = null
        dragHandleView = null
        closeButtonView = null
        resizeButtonView = null
        resizeCornerView = null
        metricsView = null
        windowLayout.clear()
        cameraIndex = -1
        resetMetricsCounter()
        gestureController.reset()
        AppLog.i("BlindSpotOverlay", "hide")
    }

    private fun surfaceTextureListener(): TextureView.SurfaceTextureListener {
        return object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                attachSurface(surfaceTexture)
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                if (previewTexture === surface) overlayMetrics.onFrameDisplayed()
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                if (previewTexture === surface) detachSurface()
                return true
            }
        }
    }

    private fun animateSideSwitch(fromSide: String, toSide: String) {
        if (fromSide == toSide) return
        val texture = textureView ?: return
        val direction = if (toSide == "right") 1f else -1f
        val distance = ((windowLayout.currentParams?.width ?: texture.width).coerceAtLeast(1) * 0.18f) * direction
        texture.animate().cancel()
        texture.alpha = 0.35f
        texture.translationX = distance
        texture.translationY = 0f
        texture.animate()
            .alpha(1f)
            .translationX(0f)
            .translationY(0f)
            .setDuration(SIDE_SWITCH_ANIMATION_MS)
            .start()
    }

    private fun resetMetricsCounter() {
        overlayMetrics.reset(windowLayout.currentParams, metricsView)
    }

    private fun updateMetricsText(fps: Float? = null) {
        overlayMetrics.updateText(windowLayout.currentParams, cameraIndex, metricsView, fps)
    }

    private fun hideFromCloseButton() {
        onClose?.invoke() ?: hide()
    }

    private fun shouldHandleRootTouch(x: Float, y: Float): Boolean {
        return BlindSpotOverlayHitTester.isOutsideControls(
            x,
            y,
            closeButtonView,
            resizeButtonView,
            dragHandleView,
            metricsView,
            resizeCornerView,
        )
    }

    companion object {
        private const val SIDE_SWITCH_ANIMATION_MS = 180L
    }
}
