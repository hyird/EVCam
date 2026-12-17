package io.github.hyird.evcam.ui.main

import android.view.Surface
import android.view.SurfaceHolder
import androidx.core.view.isVisible
import io.github.hyird.evcam.databinding.ActivityMainBinding
import io.github.hyird.evcam.service.MainPreviewServiceApi
import io.github.hyird.evcam.service.status.RecordingUiState

internal class MainPreviewBinder(
    private val binding: ActivityMainBinding,
    private val service: () -> MainPreviewServiceApi?,
) : SurfaceHolder.Callback {
    private var attachedSurface: Surface? = null
    private var lease = 0L
    private var latestState: RecordingUiState? = null

    fun bind() {
        val holder = binding.textureFront.holder
        holder.addCallback(this)
        attach(holder)
    }

    fun unbind() {
        binding.textureFront.holder.removeCallback(this)
        detach()
        latestState = null
        showPlaceholders(paused = false, ready = false)
    }

    override fun surfaceCreated(holder: SurfaceHolder) = attach(holder)

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = attach(holder)

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        detach()
        render(latestState)
    }

    private fun attach(holder: SurfaceHolder) {
        val camera = service() ?: return
        val surface = holder.surface
        if (!surface.isValid) {
            detach()
            render(latestState)
            return
        }
        if (surface === attachedSurface) return
        detach()
        attachedSurface = surface
        lease = camera.attachCompositePreviewSurface(surface)
        render(latestState)
    }

    private fun detach() {
        if (attachedSurface == null) return
        attachedSurface = null
        service()?.detachCompositePreviewSurface(lease)
        lease = 0L
        binding.fpsFront.text = "--×--\n-- fps"
    }

    fun render(state: RecordingUiState?) {
        latestState = state
        val paused = state?.previewPaused == true
        val ready = state != null && state.previewReady && state.previewLease == lease
        showPlaceholders(paused, ready)
        if (state == null || !ready) {
            val sizeLabel = state?.previewSizeLabel ?: "--×--"
            binding.fpsFront.text = "$sizeLabel\n-- fps"
            return
        }
        val fps = formatFps(state.previewFpsMilli)
        binding.fpsFront.text = "${state.previewSizeLabel}\n$fps"
    }

    private fun formatFps(fpsMilli: Long): String {
        val tenths = (fpsMilli + 50L) / 100L
        return "${tenths / 10}.${tenths % 10} fps"
    }

    private fun showPlaceholders(paused: Boolean, ready: Boolean) {
        binding.previewPlaceholderFront.isVisible = paused
        binding.previewWarmupFront.isVisible = !paused && !ready
    }
}
