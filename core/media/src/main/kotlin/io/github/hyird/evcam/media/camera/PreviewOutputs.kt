package io.github.hyird.evcam.media.camera

import android.view.Surface
import io.github.hyird.evcam.domain.camera.CAMERA_SLOT_COUNT
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.media.jni.NativeCompositor
import io.github.hyird.evcam.media.jni.NativeMetricsSnapshot
import io.github.hyird.evcam.platform.log.AppLog

/** The framework owns Surface lifetime. The mailbox owns desired leases; EGL owns actual binding. */
internal class PreviewOutputs {
    private class Target(
        val surface: Surface,
        val blindSpot: Boolean = false,
        val rotation: Int = 0,
        var correction: BlindSpotCorrection? = null,
        val lease: Long = 0,
    )

    private var native: NativeCompositor? = null
    private var main: Target? = null
    private var visible = false
    private val outputs = Array(1 + 2 * CAMERA_SLOT_COUNT) { bit ->
        OutputBinding<Target>(bit) { target -> apply(bit, target) }
    }
    val readyLease: Long get() = outputs[0].presented?.lease ?: 0L
    val deadlineMs get() = outputs.minOf { it.deadlineMs }
    fun ready(index: Int) = outputs[1 + index].presented != null

    fun bind(next: NativeCompositor?) {
        native = next
        for (output in outputs) output.bind(next != null)
    }

    fun observe(metrics: NativeMetricsSnapshot, now: Long) {
        for (output in outputs) output.observe(metrics.boundOutputs, metrics.readyOutputs, now)
    }

    fun setVisible(value: Boolean) {
        visible = value
        outputs[0].request(if (visible) main else null)
    }

    fun attachMain(surface: Surface, lease: Long) {
        main = Target(surface, lease = lease)
        if (visible) outputs[0].request(main)
    }

    fun detachMain(lease: Long) {
        if (main?.lease != lease) return
        main = null
        outputs[0].request(null)
    }

    private fun output(index: Int, secondary: Boolean) = outputs[1 + index + if (secondary) CAMERA_SLOT_COUNT else 0]

    fun set(index: Int, surface: Surface?, blindSpot: Boolean = false, secondary: Boolean = false,
            rotation: Int = 0, correction: BlindSpotCorrection? = null) {
        val output = output(index, secondary)
        val previous = output.desired
        if (previous != null && previous.surface === surface && previous.blindSpot == blindSpot && previous.rotation == rotation) {
            if (correction != null) correct(index, secondary, correction)
            return
        }
        output.request(surface?.let { Target(it, blindSpot, rotation, correction) })
    }

    fun correct(index: Int, secondary: Boolean, value: BlindSpotCorrection) {
        val output = output(index, secondary)
        val target = output.desired ?: return
        if (!target.blindSpot) return
        target.correction = value
        if (output.bound && native?.setCorrection(index, secondary, value) != true) output.rebind()
    }

    private fun apply(bit: Int, target: Target?): Boolean {
        val compositor = requireNotNull(native)
        if (target != null && !target.surface.isValid) return false
        if (bit == 0) return compositor.setComposite(target?.surface)
        val secondary = bit > CAMERA_SLOT_COUNT
        val slot = (bit - 1) % CAMERA_SLOT_COUNT
        if (!compositor.setPreview(slot, target?.surface, target?.blindSpot == true, secondary, target?.rotation ?: 0)) {
            AppLog.w("PreviewOutputs", "Cannot bind $bit: ${compositor.lastError()}")
            return false
        }
        val correction = target?.correction
        if (correction != null && !compositor.setCorrection(slot, secondary, correction)) {
            compositor.setPreview(slot, null, secondary = secondary)
            return false
        }
        return true
    }
}
