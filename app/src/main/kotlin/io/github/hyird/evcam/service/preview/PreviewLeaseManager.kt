package io.github.hyird.evcam.service.preview

import android.view.Surface
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.media.camera.CameraEngine

internal enum class PreviewOutput { PRIMARY, SECONDARY }

/** Null correction selects the fisheye adjustment path, not an uncorrected blind-spot lens. */
internal data class PreviewLens(val index: Int, val correction: BlindSpotCorrection?, val rotation: Int = 0)

internal interface PreviewCommands<S> {
    fun attach(output: PreviewOutput, lens: PreviewLens, surface: S): Boolean
    fun correct(output: PreviewOutput, index: Int, correction: BlindSpotCorrection): Boolean
    fun detach(output: PreviewOutput, index: Int)
}

internal class EnginePreviewCommands(
    private val engine: CameraEngine,
    private val displayOn: () -> Boolean,
) : PreviewCommands<Surface> {
    override fun attach(output: PreviewOutput, lens: PreviewLens, surface: Surface): Boolean =
        displayOn() && when (output) {
            PreviewOutput.PRIMARY -> engine.attachPreviewSurface(lens.index, surface, lens.correction != null, lens.correction)
            PreviewOutput.SECONDARY -> engine.attachSecondaryPreviewSurface(lens.index, surface, lens.rotation, lens.correction)
        }

    override fun correct(output: PreviewOutput, index: Int, correction: BlindSpotCorrection): Boolean = when (output) {
        PreviewOutput.PRIMARY -> engine.setPrimaryPreviewCorrection(index, correction)
        PreviewOutput.SECONDARY -> engine.setSecondaryPreviewCorrection(index, correction)
    }

    override fun detach(output: PreviewOutput, index: Int) {
        when (output) {
            PreviewOutput.PRIMARY -> engine.detachPreviewSurface(index)
            PreviewOutput.SECONDARY -> engine.detachSecondaryPreviewSurface(index)
        }
    }
}

/** Main looper only. The composite preview is independent. A target reserves both outputs even
 * while the Activity is starting, the Surface is absent, or an attach was rejected. */
internal class PreviewLeaseManager<S : Any>(private val commands: PreviewCommands<S>) {
    var session: BlindSpotSession? = null
        private set
    private var primary: Port? = null
    private var secondary: Port? = null

    fun present(next: BlindSpotSession?) {
        val previous = session
        if (previous == null && next == null) return
        session = next
        if (next == null || next.windowId != previous?.windowId) {
            primary?.retire()
            primary = null
        } else {
            primary?.retarget(next)
        }
        if (next?.secondary == null || next.secondary.displayId != previous?.secondary?.displayId) {
            secondary?.retire()
            secondary = null
        } else {
            secondary?.retarget(next)
        }
    }

    fun openPrimary(request: BlindSpotWindowRequest, floating: Boolean, dismiss: () -> Unit): BlindSpotWindow<S>? {
        val current = session ?: return null
        if (current.windowId != request.windowId || current.floating != floating) return null
        val active = primary?.window
        if (active != null) {
            if (active.request === request) return active
            if (request.order < active.request.order) return null
        }
        primary?.retire()
        val port = Port(PreviewOutput.PRIMARY, current.lens(PreviewOutput.PRIMARY))
        primary = port
        return BlindSpotWindow(request, current, port, dismiss).also { port.window = it }
    }

    fun openSecondary(): PreviewSurfaceEvents<S> {
        val current = checkNotNull(session)
        secondary?.retire()
        return Port(PreviewOutput.SECONDARY, current.lens(PreviewOutput.SECONDARY)).also { secondary = it }
    }

    fun openFisheye(index: Int): PreviewSurfaceEvents<S>? {
        if (session != null) return null
        primary?.retire()
        return Port(PreviewOutput.PRIMARY, PreviewLens(index, null)).also { primary = it }
    }

    fun closeFisheye() {
        if (session != null) return
        primary?.retire()
        primary = null
    }

    fun clear() {
        if (session != null) present(null) else closeFisheye()
    }

    private fun BlindSpotSession.lens(output: PreviewOutput) = PreviewLens(
        cameraIndex,
        correction,
        if (output == PreviewOutput.SECONDARY) checkNotNull(this.secondary).rotation else 0,
    )

    /** A port belongs to one physical window. Its lens can change independently of its Surface.
     * queued records only command acceptance; native binding and first frame belong to the engine. */
    private inner class Port(private val output: PreviewOutput, private var lens: PreviewLens) : PreviewSurfaceEvents<S> {
        var window: BlindSpotWindow<S>? = null
        private var retired = false
        private var generation: Generation? = null
        private var queued: PreviewLens? = null

        private inner class Generation(val surface: S) : AutoCloseable {
            override fun close() {
                if (generation !== this) return
                generation = null
                detach()
            }
        }

        override fun surfaceAvailable(surface: S): AutoCloseable? {
            if (retired) return null
            generation?.close()
            val next = Generation(surface)
            generation = next
            enqueue(surface)
            return next
        }

        fun retarget(next: BlindSpotSession) {
            lens = next.lens(output)
            generation?.let { enqueue(it.surface) }
            window?.publish(next)
        }

        private fun enqueue(surface: S) {
            val previous = queued
            if (previous == lens) return
            if (previous != null && previous.index != lens.index) detach()
            val accepted = if (queued != null && previous?.rotation == lens.rotation) {
                commands.correct(output, lens.index, checkNotNull(lens.correction))
            } else {
                commands.attach(output, lens, surface)
            }
            if (accepted) queued = lens
        }

        private fun detach() {
            val previous = queued ?: return
            queued = null
            commands.detach(output, previous.index)
        }

        fun retire() {
            retired = true
            generation?.close()
            window?.publish(null)
            window = null
        }
    }
}
