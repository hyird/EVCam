package io.github.hyird.evcam.ui.blindspot

import android.graphics.SurfaceTexture
import android.util.Size
import android.view.Surface
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.service.preview.BlindSpotWindow

/** TextureView owns the texture. Only this adapter creates and releases its Surface wrapper. */
internal class BlindSpotPreviewSurfaceController(
    private val window: BlindSpotWindow<Surface>,
    private val previewInputSize: (Int) -> Size?,
) {
    private var surface: Surface? = null
    private var generation: AutoCloseable? = null
    var texture: SurfaceTexture? = null
        private set

    fun attach(next: SurfaceTexture) {
        val target = window.target.value ?: return
        if (texture === next && surface?.isValid == true) return
        detach()
        val size = previewInputSize(target.cameraIndex)
        if (size != null && size.width > 0 && size.height > 0) {
            try {
                next.setDefaultBufferSize(size.width, size.height)
            } catch (error: IllegalStateException) {
                AppLog.w("BlindSpotOverlay", "preview buffer unavailable size=$size", error)
                return
            }
        }
        val wrapper = Surface(next)
        val lease = window.surfaceAvailable(wrapper)
        if (lease == null) {
            wrapper.release()
            return
        }
        texture = next
        surface = wrapper
        generation = lease
    }

    fun detach() {
        val previous = surface ?: return
        surface = null
        texture = null
        generation?.close()
        generation = null
        previous.release()
    }
}
