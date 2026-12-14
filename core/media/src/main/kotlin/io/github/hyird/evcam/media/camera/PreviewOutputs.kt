package io.github.hyird.evcam.media.camera

import android.view.Surface
import io.github.hyird.evcam.domain.camera.CAMERA_SLOT_COUNT
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.media.jni.NativeCompositor
import io.github.hyird.evcam.platform.log.AppLog

/** Borrowed UI surfaces outlive a resolution change, but never own EGL resources. */
internal class PreviewOutputs {
    private class Target(val surface: Surface, val blindSpot: Boolean, val rotation: Int) {
        var correction: BlindSpotCorrection? = null
    }

    private val primary = arrayOfNulls<Target>(CAMERA_SLOT_COUNT)
    private val secondary = arrayOfNulls<Target>(CAMERA_SLOT_COUNT)
    private var main: Surface? = null
    private var visible = false
    private var attached: Surface? = null
    private var native: NativeCompositor? = null

    fun bind(next: NativeCompositor?) {
        native = next
        attached = null
        if (next == null) return
        updateMain()
        for (i in primary.indices) {
            primary[i]?.let { apply(i, it, false) }
            secondary[i]?.let { apply(i, it, true) }
        }
    }

    fun setVisible(value: Boolean) {
        visible = value
        updateMain()
    }

    fun attachMain(surface: Surface) {
        main = surface
        updateMain()
    }

    fun detachMain(surface: Surface) {
        if (main !== surface) return
        main = null
        updateMain()
    }

    private fun updateMain() {
        val compositor = native ?: return
        val next = main?.takeIf { visible && it.isValid }
        if (attached === next) return
        if (compositor.setComposite(next)) attached = next
        else AppLog.w(TAG, "Cannot attach main preview: ${compositor.lastError()}")
    }

    fun set(index: Int, surface: Surface?, blindSpot: Boolean = false, secondary: Boolean = false, rotation: Int = 0) {
        val targets = if (secondary) this.secondary else primary
        val target = surface?.let { Target(it, blindSpot, rotation) }
        if (target?.surface === targets[index]?.surface) target?.correction = targets[index]?.correction
        targets[index] = target
        apply(index, target, secondary)
    }

    fun correct(index: Int, value: BlindSpotCorrection) {
        val target = secondary[index] ?: return
        target.correction = value
        native?.setCorrection(index, value)
    }

    private fun apply(index: Int, target: Target?, secondary: Boolean) {
        val compositor = native ?: return
        val surface = target?.surface?.takeIf { it.isValid }
        if (!compositor.setPreview(index, surface, target?.blindSpot == true, secondary, target?.rotation ?: 0)) {
            AppLog.w(TAG, "Cannot attach preview $index: ${compositor.lastError()}")
        } else if (surface != null) {
            target.correction?.let { compositor.setCorrection(index, it) }
        }
    }

    private companion object { const val TAG = "PreviewOutputs" }
}
