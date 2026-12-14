package io.github.hyird.evcam.ui.blindspot

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.Gravity
import android.view.TextureView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.BlindSpotSettings
import io.github.hyird.evcam.service.CameraServiceCommands
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

class BlindSpotSmallWindowActivity : AppCompatActivity(), TextureView.SurfaceTextureListener {
    private var presentation: Job? = null
    private var previewTexture: SurfaceTexture? = null
    private val serviceBinder = BlindSpotSmallWindowServiceBinder(
        activity = this,
        currentTarget = { target },
        onConnected = { attachPreviewIfReady() },
    )
    private val metrics = BlindSpotOverlayMetrics { index -> serviceBinder.previewRenderedFrames(index) }
    private val revealController by lazy {
        BlindSpotSmallWindowRevealController(
            window = window,
            isClosed = { isFinishing || isDestroyed },
            currentTarget = { target },
            afterReveal = { reason -> flymeChrome.disable("reveal/$reason") },
        )
    }
    private var textureView: TextureView? = null
    private var target = BlindSpotSmallWindowTarget(side = "left", cameraIndex = -1)
    private var correction = BlindSpotCorrection()
    private var finishRequestedByService = false
    private val flymeChrome = BlindSpotFlymeWindowChromeController(this)

    private fun startPresentation() {
        presentation?.cancel()
        presentation = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // The transparent window also needs a timeout if no texture ever arrives.
                revealController.scheduleFallback(this)
                launch {
                    delay(FLYME_CAPTION_DELAY_MS)
                    if (!isFinishing) flymeChrome.disable("create/delayed")
                }
                if (previewTexture != null) {
                    resetMetrics()
                    metrics.samplePeriodically { updateMetricsText() }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeActivity = WeakReference(this)
        onBackPressedDispatcher.addCallback(this) { finish() }
        BlindSpotSmallWindowTaskCleaner.removeOtherFlymeSmallWindowTasks(this)
        flymeChrome.disable("create")
        configureWindow()
        buildContent()
        applyIntent(intent)
        serviceBinder.bind()
        AppLog.i(TAG, "onCreate side=${target.side} index=${target.cameraIndex}")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntent(intent)
        attachPreviewIfReady()
        flymeChrome.disable("new_intent")
        AppLog.i(TAG, "onNewIntent side=${target.side} index=${target.cameraIndex}")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) flymeChrome.disable("focus")
    }

    override fun onResume() {
        super.onResume()
        flymeChrome.disable("resume")
    }

    override fun onDestroy() {
        presentation?.cancel()
        previewTexture = null
        textureView?.surfaceTextureListener = null
        serviceBinder.unbind()
        if (activeActivity?.get() === this) {
            activeActivity = null
            if (isFinishing && !finishRequestedByService) CameraServiceCommands.hideBlindSpotPreview(this)
        }
        super.onDestroy()
        AppLog.i(TAG, "onDestroy side=${target.side} index=${target.cameraIndex} serviceClose=$finishRequestedByService")
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        if (textureView?.surfaceTexture !== surface || isFinishing || isDestroyed) return
        previewTexture = surface
        startPresentation()
        attachPreviewIfReady()
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        if (previewTexture === surface) applyPreviewTransform()
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        if (previewTexture !== surface) return
        metrics.onFrameDisplayed()
        if (!revealController.revealed) revealController.reveal("first_frame")
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        if (previewTexture !== surface) return true
        previewTexture = null
        presentation?.cancel()
        presentation = null
        serviceBinder.detach()
        revealController.markFrameLost()
        return true
    }

    private fun configureWindow() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = true
        window.attributes = window.attributes.apply {
            width = ViewGroup.LayoutParams.MATCH_PARENT
            height = ViewGroup.LayoutParams.MATCH_PARENT
            alpha = 0f
        }
    }

    private fun buildContent() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        textureView = TextureView(this).apply {
            isOpaque = false
            surfaceTextureListener = this@BlindSpotSmallWindowActivity
        }
        root.addView(
            textureView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            ),
        )
        setContentView(root)
        flymeChrome.disable("content")
    }

    private fun applyIntent(intent: Intent?) {
        val nextTarget = BlindSpotSmallWindowIntents.targetFrom(intent) { side ->
            serviceBinder.previewIndexForPosition(side)
        }
        val targetChanged = target != nextTarget
        target = nextTarget
        correction = BlindSpotSettings.previewCorrection(this, target.side)
        applyPreviewTransform()
        if (targetChanged || !revealController.revealed) {
            revealController.resetAndHide()
            startPresentation()
        } else {
            updateMetricsText()
        }
    }

    private fun attachPreviewIfReady() {
        serviceBinder.attachIfReady(target.cameraIndex, textureView)
        applyPreviewTransform()
    }

    private fun finishFromService() {
        finishRequestedByService = true
        finish()
    }

    private fun applyPreviewTransform() {
        BlindSpotTransform.apply(textureView, correction)
    }

    private fun resetMetrics() {
        metrics.reset(null, null)
    }

    private fun updateMetricsText() {
        val width = textureView?.width ?: 0
        val height = textureView?.height ?: 0
        metrics.updateText(width, height, target.cameraIndex, null)
    }

    companion object {
        private const val TAG = "BlindSpotSmallWindow"
        private const val FLYME_CAPTION_DELAY_MS = 700L

        @Volatile private var activeActivity: WeakReference<BlindSpotSmallWindowActivity>? = null

        fun show(context: Context, side: String, cameraIndex: Int) {
            val normalizedSide = BlindSpotSmallWindowIntents.normalizeSide(side)
            val intent = BlindSpotSmallWindowIntents.startIntent(context, normalizedSide, cameraIndex)
            val options = BlindSpotSmallWindowIntents.startOptions()
            AppLog.i(TAG, "start master blind spot small window side=$normalizedSide index=$cameraIndex systemDefaultWindow=true")
            context.startActivity(intent, options)
        }

        internal fun updateActiveCorrection(side: String, next: BlindSpotCorrection) {
            val activity = activeActivity?.get() ?: return
            if (activity.isFinishing || activity.isDestroyed || activity.target.side != side) return
            if (activity.correction == next) return
            activity.correction = next
            activity.applyPreviewTransform()
        }

        fun finishActiveFromService() {
            val activity = activeActivity?.get() ?: return
            activity.finishFromService()
        }

    }
}
