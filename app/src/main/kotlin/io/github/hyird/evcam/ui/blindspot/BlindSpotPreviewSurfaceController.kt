package io.github.hyird.evcam.ui.blindspot

import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import io.github.hyird.evcam.platform.log.AppLog

internal class BlindSpotPreviewSurfaceController(
    private val attachPreview: (Int, Surface) -> Unit,
    private val detachPreview: (Int, Surface) -> Unit,
    private val previewInputSize: (Int) -> Size?,
) {
    private var previewSurface: Surface? = null
    private var previewSurfaceTexture: SurfaceTexture? = null
    private var attachedPreviewIndex: Int = -1

    fun isAttached(index: Int): Boolean = attachedPreviewIndex == index && previewSurface?.isValid == true

    fun attach(index: Int, surfaceTexture: SurfaceTexture) {
        val startedMs = SystemClock.elapsedRealtime()
        if (attachedPreviewIndex == index && previewSurfaceTexture === surfaceTexture && previewSurface?.isValid == true) return
        detach()
        configurePreviewBufferSize(index, surfaceTexture)
        val surface = Surface(surfaceTexture)
        previewSurface = surface
        previewSurfaceTexture = surfaceTexture
        attachedPreviewIndex = index
        attachPreview(index, surface)
        AppLog.perf("BlindSpotPerf", "attachPreview", SystemClock.elapsedRealtime() - startedMs, "index=$index valid=${surface.isValid}")
    }

    fun detach() {
        val surface = previewSurface ?: return
        detachPreview(attachedPreviewIndex, surface)
        surface.release()
        previewSurface = null
        previewSurfaceTexture = null
        attachedPreviewIndex = -1
    }

    private fun configurePreviewBufferSize(index: Int, surfaceTexture: SurfaceTexture) {
        val size = previewInputSize(index) ?: return
        if (size.width <= 0 || size.height <= 0) return
        val startedMs = SystemClock.elapsedRealtime()
        runCatching { surfaceTexture.setDefaultBufferSize(size.width, size.height) }
            .onSuccess {
                val elapsedMs = SystemClock.elapsedRealtime() - startedMs
                if (elapsedMs >= 5L) {
                    AppLog.perf(
                        "BlindSpotPerf",
                        "setBufferSize",
                        elapsedMs,
                        "index=$index size=${size.width}x${size.height}"
                    )
                }
            }
            .onFailure {
                AppLog.w(
                    "BlindSpotOverlay",
                    "set preview buffer size failed index=$index size=${size.width}x${size.height}",
                    it
                )
            }
    }
}
