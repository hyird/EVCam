package io.github.hyird.evcam.service.preview

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Size
import android.view.Surface
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.BlindSpotSettings
import io.github.hyird.evcam.ui.blindspot.BlindSpotOverlay
import io.github.hyird.evcam.ui.blindspot.BlindSpotSmallWindowActivity
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

internal class BlindSpotWindowCoordinator(
    private val context: Context,
    private val scope: CoroutineScope,
    private val isDisplayPowerOn: () -> Boolean,
    private val isUiVisible: () -> Boolean,
    private val shouldAvoidWindow: () -> Boolean,
    private val avoidanceTarget: () -> String?,
    private val windowMode: () -> String,
    private val correctionForSide: (String) -> BlindSpotCorrection,
    private val previewIndexForSide: (String) -> Int?,
    private val previewDescription: (Int) -> String,
    private val attachPreview: (Int, Surface, BlindSpotCorrection) -> Unit,
    private val updatePrimaryCorrection: (Int, BlindSpotCorrection) -> Unit,
    private val detachPreview: (Int, Surface) -> Unit,
    private val previewInputSize: (Int) -> Size?,
    private val renderedFrames: (Int) -> Long,
    private val hideFisheyePreview: () -> Unit,
    private val hideUi: () -> Unit,
    private val showToast: (String) -> Unit,
    private val onSecondaryTargetChanged: (String?, Int) -> Unit = { _, _ -> },
    private val hideDelayMs: () -> Long = { OFF_HIDE_DEBOUNCE_MS },
) {
    private var cameraIndex = -1
    private var activeSide: String? = null
    private var activeWindowMode: String? = null
    private var activeSessionId: Long = 0L
    private var floatingOverlay: BlindSpotOverlay? = null
    private var pending: Job? = null

    val activeCameraIndex: Int
        get() = cameraIndex

    val currentSide: String?
        get() = activeSide

    fun showPreview(side: String) {
        cancelPendingShowHide()
        if (canShow(side)) showNow(side, forceRefresh = true)
    }

    fun updateWindow(side: String, correction: BlindSpotCorrection) {
        if (activeSide != side || cameraIndex < 0) return
        val mode = normalizedWindowMode()
        if (activeWindowMode != mode) {
            showWindow(mode, side, cameraIndex, correction)
        } else if (mode == BlindSpotSettings.WINDOW_MODE_FLOATING_OVERLAY) {
            floatingOverlay?.updateCorrection(side, correction)
            updatePrimaryCorrection(cameraIndex, correction)
        } else {
            BlindSpotSessionStore.publish(BlindSpotSession(activeSessionId, side, cameraIndex, correction))
            updatePrimaryCorrection(cameraIndex, correction)
        }
    }

    fun handleTurnSignal(side: String, on: Boolean) {
        cancelPendingShowHide()
        if (!on) {
            if (activeSide != side) return
            val delayMs = hideDelayMs()
            schedule(delayMs) {
                hide()
                AppLog.i(TAG, "blind spot signal off side=$side, hide after ${delayMs}ms")
            }
            return
        }
        if (!canShow(side)) return
        if (isUiVisible()) {
            AppLog.i(TAG, "blind spot hide preview UI before small window side=$side")
            hideUi()
            schedule(SHOW_AFTER_UI_HIDE_MS) {
                if (canShow(side)) showNow(side)
            }
        } else {
            showNow(side)
        }
    }

    fun dismissSession(sessionId: Long) {
        if (sessionId != 0L && sessionId == activeSessionId) {
            hide()
        }
    }

    fun hide() {
        cancelPendingShowHide()
        val index = cameraIndex
        hideAllWindows()
        onSecondaryTargetChanged(null, -1)
        cameraIndex = -1
        activeSide = null
        activeWindowMode = null
        activeSessionId = 0L
        AppLog.i(TAG, "blind spot window hidden index=$index")
    }

    private fun canShow(side: String): Boolean {
        if (!isDisplayPowerOn()) {
            AppLog.w(TAG, "blind spot show skipped: display off side=$side")
            return false
        }
        if (shouldAvoidWindow()) {
            AppLog.i(TAG, "blind spot show skipped: blind spot avoidance active target=${avoidanceTarget()} side=$side")
            return false
        }
        return true
    }

    private fun showNow(side: String, forceRefresh: Boolean = false) {
        val startedMs = SystemClock.elapsedRealtime()
        val index = previewIndexForSide(side) ?: run {
            AppLog.w(TAG, "blind spot show skipped: no preview index for side=$side")
            return
        }
        val mode = normalizedWindowMode()
        val correction = correctionForSide(side)
        val previousIndex = cameraIndex
        val previousSide = activeSide
        val previousMode = activeWindowMode

        if (previousIndex == index && previousSide == side && previousMode == mode) {
            if (forceRefresh) {
                showWindow(mode, side, index, correction)
                onSecondaryTargetChanged(side, index)
                AppLog.i(TAG, "blind spot window refreshed mode=$mode side=$side index=$index")
            } else {
                AppLog.i(TAG, "blind spot show skipped: already active mode=$mode side=$side index=$index")
            }
            return
        }

        hideFisheyePreview()
        cameraIndex = index
        // Keep secondary display updated immediately on side switch without tearing down its SurfaceView.
        onSecondaryTargetChanged(side, index)

        if (mode == BlindSpotSettings.WINDOW_MODE_FLOATING_OVERLAY && !canDrawFloatingOverlay()) {
            AppLog.w(TAG, "blind spot floating overlay skipped: overlay permission missing side=$side index=$index")
            hideAllWindows()
            activeSide = side
            activeWindowMode = mode
            showToast("补盲悬浮窗需要悬浮窗权限")
            return
        }

        AppLog.i(TAG, "blind spot show window mode=$mode side=$side ${previewDescription(index)}")
        if (previousIndex >= 0 && previousMode != mode) {
            hideWindow(previousMode)
            activeSide = null
            activeWindowMode = null
            schedule(recreateDelayMs(previousIndex, index, previousMode, mode)) {
                if (!canShow(side)) {
                    cameraIndex = -1
                    onSecondaryTargetChanged(null, -1)
                    return@schedule
                }
                val currentMode = normalizedWindowMode()
                showWindow(currentMode, side, index, correctionForSide(side))
                onSecondaryTargetChanged(side, index)
                AppLog.i(TAG, "blind spot window recreated mode=$currentMode side=$side ${previewDescription(index)}")
            }
        } else {
            showWindow(mode, side, index, correction)
        }
        AppLog.perf("BlindSpotPerf", "show", SystemClock.elapsedRealtime() - startedMs, "mode=$mode side=$side index=$index previous=$previousIndex")
    }

    private fun showWindow(mode: String, side: String, index: Int, correction: BlindSpotCorrection) {
        activeSide = side
        activeWindowMode = mode
        when (mode) {
            BlindSpotSettings.WINDOW_MODE_FLOATING_OVERLAY -> {
                activeSessionId = 0L
                BlindSpotSessionStore.publish(null)
                floatingOverlay().show(side, index, correction)
            }
            else -> {
                floatingOverlay?.hide()
                val sessionId = sessionCounter.incrementAndGet()
                activeSessionId = sessionId
                BlindSpotSessionStore.publish(BlindSpotSession(sessionId, side, index, correction))
                BlindSpotSmallWindowActivity.show(context, sessionId, side, index)
            }
        }
    }

    private fun hideWindow(mode: String?) {
        when (mode) {
            BlindSpotSettings.WINDOW_MODE_FLOATING_OVERLAY -> floatingOverlay?.hide()
            BlindSpotSettings.WINDOW_MODE_SYSTEM_SMALL_WINDOW -> {
                activeSessionId = 0L
                BlindSpotSessionStore.publish(null)
            }
            else -> hideAllWindows()
        }
    }

    private fun hideAllWindows() {
        floatingOverlay?.hide()
        activeSessionId = 0L
        BlindSpotSessionStore.publish(null)
    }

    private fun floatingOverlay(): BlindSpotOverlay {
        return floatingOverlay ?: BlindSpotOverlay(
            context = context,
            parentScope = scope,
            attachPreview = attachPreview,
            updateCorrectionInEngine = updatePrimaryCorrection,
            detachPreview = detachPreview,
            previewInputSize = previewInputSize,
            renderedFrames = renderedFrames,
            onClose = { hide() },
        ).also { floatingOverlay = it }
    }

    private fun normalizedWindowMode(): String {
        return if (windowMode() == BlindSpotSettings.WINDOW_MODE_FLOATING_OVERLAY) {
            BlindSpotSettings.WINDOW_MODE_FLOATING_OVERLAY
        } else {
            BlindSpotSettings.WINDOW_MODE_SYSTEM_SMALL_WINDOW
        }
    }

    private fun canDrawFloatingOverlay(): Boolean =
        Settings.canDrawOverlays(context)

    private fun recreateDelayMs(previousIndex: Int, index: Int, previousMode: String?, mode: String): Long {
        if (previousIndex == index && previousMode != mode) return RECREATE_SAME_INDEX_WINDOW_DELAY_MS
        return RECREATE_SMALL_WINDOW_DELAY_MS
    }

    private fun schedule(delayMs: Long, action: () -> Unit) {
        pending = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (delayMs > 0) delay(delayMs) else yield()
            pending = null
            action()
        }
    }

    private fun cancelPendingShowHide() {
        pending?.cancel()
        pending = null
        if (activeSide == null) cameraIndex = -1
    }

    private companion object {
        private const val TAG = "CameraService"
        private const val SHOW_AFTER_UI_HIDE_MS = 300L
        private const val RECREATE_SMALL_WINDOW_DELAY_MS = 0L
        private const val RECREATE_SAME_INDEX_WINDOW_DELAY_MS = 120L
        private const val OFF_HIDE_DEBOUNCE_MS = 500L
        private val sessionCounter = AtomicLong(0L)
    }
}
