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
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.service.preview.BlindSpotSession
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class BlindSpotSmallWindowActivity : AppCompatActivity(), TextureView.SurfaceTextureListener {
    private var presentation: Job? = null
    private var previewTexture: SurfaceTexture? = null
    private val serviceBinder = BlindSpotSmallWindowServiceBinder(this, ::applySession)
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
    private var target: BlindSpotSession? = null
    private var pendingBack = false
    private val flymeChrome = BlindSpotFlymeWindowChromeController(this)

    private fun startPresentation() {
        presentation?.cancel()
        presentation = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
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
        onBackPressedDispatcher.addCallback(this) {
            if (target == null) pendingBack = true else finish()
        }
        flymeChrome.disable("create")
        configureWindow()
        buildContent()
        serviceBinder.bind(BlindSpotSmallWindowIntents.windowId(intent))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (isFinishing || isDestroyed) return
        val id = BlindSpotSmallWindowIntents.windowId(intent)
        if (id == 0L || id < BlindSpotSmallWindowIntents.windowId(this.intent)) return
        setIntent(intent)
        pendingBack = false
        serviceBinder.onLaunch(id)
        flymeChrome.disable("new_intent")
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
        // A finishing Activity stops observing new targets. Only dismiss the session it showed.
        if (isFinishing) target?.let { serviceBinder.dismiss(it.sessionId) }
        serviceBinder.unbind()
        super.onDestroy()
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        if (textureView?.surfaceTexture !== surface || isFinishing || isDestroyed) return
        previewTexture = surface
        if (target != null) {
            serviceBinder.attachIfReady(textureView)
            startPresentation()
        }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        if (previewTexture !== surface || target == null || isFinishing) return
        metrics.onFrameDisplayed()
        if (!revealController.revealed) revealController.reveal("first_frame")
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        if (previewTexture !== surface) return true
        previewTexture = null
        presentation?.cancel()
        presentation = null
        serviceBinder.detach()
        revealController.resetAndHide()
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

    private fun applySession(session: BlindSpotSession?) {
        val previous = target
        target = session
        if (session == null || pendingBack) {
            presentation?.cancel()
            finish()
            return
        }
        if (previous == null) BlindSpotSmallWindowTaskCleaner.removeOtherFlymeSmallWindowTasks(this)
        if (previous?.sessionId == session.sessionId) return
        serviceBinder.attachIfReady(textureView)
        if (previous?.cameraIndex != session.cameraIndex || previous.windowId != session.windowId) {
            revealController.resetAndHide()
            if (previewTexture != null) startPresentation()
        }
    }

    private fun resetMetrics() {
        metrics.reset(null, null)
    }

    private fun updateMetricsText() {
        val width = textureView?.width ?: 0
        val height = textureView?.height ?: 0
        metrics.updateText(width, height, target?.cameraIndex ?: return, null)
    }

    companion object {
        private const val TAG = "BlindSpotSmallWindow"
        private const val FLYME_CAPTION_DELAY_MS = 700L

        internal fun show(context: Context, windowId: Long) {
            val intent = BlindSpotSmallWindowIntents.startIntent(context, windowId)
            AppLog.i(TAG, "start blind spot small window id=$windowId")
            context.startActivity(intent, BlindSpotSmallWindowIntents.startOptions())
        }
    }
}
