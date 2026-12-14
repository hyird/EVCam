package io.github.hyird.evcam.ui.main

import android.view.Surface
import android.view.SurfaceHolder
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.isVisible
import io.github.hyird.evcam.databinding.ActivityMainBinding
import io.github.hyird.evcam.service.MainPreviewServiceApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class MainPreviewBinder(
    private val binding: ActivityMainBinding,
    private val scope: CoroutineScope,
    private val service: () -> MainPreviewServiceApi?,
) : SurfaceHolder.Callback {
    private var attachedSurface: Surface? = null
    private var previewSizeLabel: String? = null
    private var fpsPoller: Job? = null

    fun bind() {
        val holder = binding.textureFront.holder
        holder.addCallback(this)
        // The SurfaceView may already have been created before the service connected.
        attach(holder)
    }

    fun unbind() {
        binding.textureFront.holder.removeCallback(this)
        detach()
        showPlaceholders(paused = false, ready = false)
    }

    override fun surfaceCreated(holder: SurfaceHolder) = attach(holder)

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = attach(holder)

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        detach()
        updatePlaceholders()
    }

    private fun attach(holder: SurfaceHolder) {
        val camera = service() ?: return
        val surface = holder.surface
        if (!surface.isValid) {
            detach()
            updatePlaceholders()
            return
        }
        if (surface === attachedSurface) return
        detach()
        attachedSurface = surface
        camera.attachCompositePreviewSurface(surface)
        showPlaceholders(camera.isPreviewPausedByAvoidance(), ready = false)
        updateSizeAndFps(camera, ready = false)
        fpsPoller = scope.launch {
            while (true) {
                delay(FPS_POLL_INTERVAL_MS)
                val ready = camera.compositePreviewRenderedFrames() > 0L
                showPlaceholders(camera.isPreviewPausedByAvoidance(), ready)
                updateSizeAndFps(camera, ready)
            }
        }
    }

    private fun detach() {
        val surface = attachedSurface ?: return
        attachedSurface = null
        fpsPoller?.cancel()
        fpsPoller = null
        service()?.detachCompositePreviewSurface(surface)
        binding.fpsFront.text = "--×--\n-- fps"
    }

    fun updatePlaceholders() {
        val camera = service() ?: return
        showPlaceholders(
            paused = camera.isPreviewPausedByAvoidance(),
            ready = attachedSurface != null && camera.compositePreviewRenderedFrames() > 0L,
        )
    }

    private fun showPlaceholders(paused: Boolean, ready: Boolean) {
        binding.previewPlaceholderFront.isVisible = paused
        binding.previewWarmupFront.isVisible = !paused && !ready
    }

    private fun updateSizeAndFps(camera: MainPreviewServiceApi, ready: Boolean) {
        val label = camera.compositePreviewSizeLabel()
        if (previewSizeLabel != label && label.firstOrNull()?.isDigit() == true) {
            previewSizeLabel = label
            val view = binding.textureFront
            val params = view.layoutParams as ConstraintLayout.LayoutParams
            params.dimensionRatio = label.replace('×', ':')
            view.layoutParams = params
        }
        val fps = if (ready) formatFps(camera.compositePreviewFpsMilli()) else "-- fps"
        binding.fpsFront.text = "$label\n$fps"
    }

    private fun formatFps(fpsMilli: Long): String {
        val tenths = (fpsMilli + 50L) / 100L
        return "${tenths / 10}.${tenths % 10} fps"
    }

    private companion object {
        const val FPS_POLL_INTERVAL_MS = 500L
    }
}
