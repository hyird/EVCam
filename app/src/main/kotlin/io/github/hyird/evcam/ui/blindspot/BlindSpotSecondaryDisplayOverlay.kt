package io.github.hyird.evcam.ui.blindspot

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.FrameLayout
import io.github.hyird.evcam.domain.settings.SettingsSnapshot.SecondaryDisplay
import io.github.hyird.evcam.platform.log.AppLog

/** The service and SurfaceHolder callbacks share the main looper. Detach before removing a window. */
internal class BlindSpotSecondaryDisplayOverlay(private val appContext: Context) {
    private var windowManager: WindowManager? = null
    private var rootView: FrameLayout? = null
    private val metrics = DisplayMetrics()
    private var config: SecondaryDisplay? = null
    private var surface: Surface? = null
    private var onSurfaceReady: ((Surface, Int) -> Unit)? = null
    private var onSurfaceDestroyed: (() -> Unit)? = null
    private var generation = 0

    val currentSurface: Surface?
        get() = surface

    fun show(
        config: SecondaryDisplay,
        onSurfaceReady: (Surface, Int) -> Unit,
        onSurfaceDestroyed: () -> Unit,
    ) {
        hide()
        val displayManager = appContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val display = displayManager.getDisplay(config.displayId)
        if (display == null) {
            AppLog.w(TAG, "secondary display not found id=${config.displayId}")
            return
        }

        this.config = config
        this.onSurfaceReady = onSurfaceReady
        this.onSurfaceDestroyed = onSurfaceDestroyed
        val gen = generation
        val displayContext = appContext.createDisplayContext(display)
        val wm = displayContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)

        val container = FrameLayout(displayContext)
        // Rotation and correction are handled at the native GL level.
        val sv = SurfaceView(displayContext)
        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                if (gen != generation) return
                val current = this@BlindSpotSecondaryDisplayOverlay.config ?: return
                if (holder.surface.isValid) {
                    surface = holder.surface
                    onSurfaceReady(holder.surface, current.rotation)
                }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
                if (gen == generation) AppLog.d(TAG, "secondary display surface changed ${w}x$h format=$format")
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (gen != generation) return
                surface = null
                onSurfaceDestroyed()
            }
        })
        updateBorder(container, config.showBorder)
        container.addView(sv, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
            Gravity.CENTER,
        ))

        val params = WindowManager.LayoutParams(
            config.width,
            config.height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            updateBounds(this, config)
        }

        runCatching { wm.addView(container, params) }.onFailure {
            AppLog.w(TAG, "failed to add secondary display overlay", it)
            clearState()
            return
        }

        windowManager = wm
        rootView = container
        AppLog.i(TAG, "secondary display overlay shown id=${config.displayId} rotation=${config.rotation}")
    }

    fun updateLayout(next: SecondaryDisplay): Boolean {
        val previous = config ?: return false
        if (previous.displayId != next.displayId) return false
        val view = rootView ?: return false
        val wm = windowManager ?: return false
        if (previous == next) return true
        val params = view.layoutParams as WindowManager.LayoutParams
        if (updateBounds(params, next)) {
            try {
                wm.updateViewLayout(view, params)
            } catch (error: IllegalArgumentException) {
                AppLog.w(TAG, "secondary window no longer attached", error)
                return false
            }
        }
        if (next.showBorder != previous.showBorder) updateBorder(view, next.showBorder)
        config = next
        if (next.rotation != previous.rotation) {
            surface?.let { onSurfaceReady?.invoke(it, next.rotation) }
        }
        return true
    }

    private fun updateBounds(params: WindowManager.LayoutParams, config: SecondaryDisplay): Boolean {
        val width = config.width.coerceAtMost(metrics.widthPixels)
        val height = config.height.coerceAtMost(metrics.heightPixels)
        val x = secondaryOffset(config.x, metrics.widthPixels, width, config.rotation)
        val y = secondaryOffset(config.y, metrics.heightPixels, height, config.rotation)
        if (params.width == width && params.height == height && params.x == x && params.y == y) return false
        params.width = width
        params.height = height
        params.x = x
        params.y = y
        return true
    }

    private fun updateBorder(container: FrameLayout, show: Boolean) {
        container.foreground = if (show) GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setStroke(4, Color.WHITE)
        } else null
    }

    fun hide() {
        generation++
        val wm = windowManager
        val view = rootView
        val destroyCallback = onSurfaceDestroyed
        clearState()
        if (wm == null || view == null) return

        // Detach native preview for the old surface before the view is removed.
        destroyCallback?.invoke()
        runCatching { wm.removeViewImmediate(view) }.onFailure {
            AppLog.w(TAG, "failed to remove secondary display overlay", it)
        }
        AppLog.i(TAG, "secondary display overlay hidden")
    }

    private fun clearState() {
        rootView = null
        windowManager = null
        config = null
        surface = null
        onSurfaceReady = null
        onSurfaceDestroyed = null
    }

    private companion object {
        private const val TAG = "BlindSpotSecondary"
    }
}

internal fun secondaryOffset(offset: Int, displaySize: Int, windowSize: Int, rotation: Int): Int {
    val maxOffset = displaySize - windowSize
    val visible = offset.coerceIn(0, maxOffset)
    return if (rotation == 180) maxOffset - visible else visible
}
