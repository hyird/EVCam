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
import io.github.hyird.evcam.service.CameraServiceCommands
import io.github.hyird.evcam.service.preview.BlindSpotSession
import io.github.hyird.evcam.service.preview.BlindSpotSessionStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
    private var target = BlindSpotSmallWindowTarget(sessionId = 0L, side = "left", cameraIndex = -1)
    private var correction = BlindSpotCorrection()
    private var closedByService = false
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
        // If the session was cancelled while AMS was launching this Activity, close immediately.
        val activeSession = BlindSpotSessionStore.flow.value
        if (activeSession == null) {
            closedByService = true
            finish()
            return
        }
        onBackPressedDispatcher.addCallback(this) { finish() }
        BlindSpotSmallWindowTaskCleaner.removeOtherFlymeSmallWindowTasks(this)
        flymeChrome.disable("create")
        configureWindow()
        buildContent()
        applySession(activeSession)
        serviceBinder.bind()
        observeSessionStore()
        AppLog.i(TAG, "onCreate session=${target.sessionId} side=${target.side} index=${target.cameraIndex}")
    }

    private fun observeSessionStore() {
        lifecycleScope.launch {
            BlindSpotSessionStore.flow.collect { session ->
                if (session == null) {
                    closedByService = true
                    if (!isFinishing && !isDestroyed) finish()
                } else {
                    applySession(session)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val session = BlindSpotSessionStore.flow.value
        if (session == null) {
            closedByService = true
            finish()
            return
        }
        applySession(session)
        flymeChrome.disable("new_intent")
        AppLog.i(TAG, "onNewIntent session=${target.sessionId} side=${target.side} index=${target.cameraIndex}")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) flymeChrome.disable("focus")
    }

    override fun onResume() {
        super.onResume()
        if (BlindSpotSessionStore.flow.value == null) {
            closedByService = true
            finish()
            return
        }
        flymeChrome.disable("resume")
    }

    override fun onDestroy() {
        presentation?.cancel()
        previewTexture = null
        textureView?.surfaceTextureListener = null
        val dismissedSessionId = target.sessionId
        if (isFinishing && !closedByService && dismissedSessionId != 0L) {
            serviceBinder.dismissSession(dismissedSessionId)
            if (BlindSpotSessionStore.flow.value?.sessionId == dismissedSessionId) {
                CameraServiceCommands.hideBlindSpotPreview(this)
            }
        }
        serviceBinder.unbind()
        super.onDestroy()
        AppLog.i(TAG, "onDestroy session=$dismissedSessionId side=${target.side} index=${target.cameraIndex} serviceClose=$closedByService")
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        if (textureView?.surfaceTexture !== surface || isFinishing || isDestroyed) return
        previewTexture = surface
        startPresentation()
        attachPreviewIfReady()
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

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

    private fun applySession(session: BlindSpotSession) {
        val nextTarget = BlindSpotSmallWindowTarget(session.sessionId, session.side, session.cameraIndex)
        val slotChanged = target.side != nextTarget.side || target.cameraIndex != nextTarget.cameraIndex
        val correctionChanged = correction != session.correction
        target = nextTarget
        correction = session.correction
        if (slotChanged || correctionChanged) {
            attachPreviewIfReady()
        }
        if (slotChanged || !revealController.revealed) {
            revealController.resetAndHide()
            startPresentation()
        } else {
            updateMetricsText()
        }
    }

    private fun attachPreviewIfReady() {
        serviceBinder.attachIfReady(target.cameraIndex, textureView, correction)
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

        fun show(context: Context, sessionId: Long, side: String, cameraIndex: Int) {
            val normalizedSide = BlindSpotSmallWindowIntents.normalizeSide(side)
            val intent = BlindSpotSmallWindowIntents.startIntent(context, sessionId, normalizedSide, cameraIndex)
            val options = BlindSpotSmallWindowIntents.startOptions()
            AppLog.i(TAG, "start master blind spot small window session=$sessionId side=$normalizedSide index=$cameraIndex")
            context.startActivity(intent, options)
        }
    }
}
