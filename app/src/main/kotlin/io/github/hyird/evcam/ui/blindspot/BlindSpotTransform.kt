package io.github.hyird.evcam.ui.blindspot

import android.graphics.Matrix
import android.view.TextureView
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.platform.settings.BlindSpotSettings

object BlindSpotTransform {
    fun apply(
        texture: TextureView?,
        correction: BlindSpotCorrection,
    ) {
        if (texture == null || texture.width <= 0 || texture.height <= 0) return
        val transform = matrix(texture, correction)
        texture.isOpaque = transform.isIdentity
        texture.setTransform(transform)
    }

    private fun matrix(
        texture: TextureView,
        correction: BlindSpotCorrection,
    ): Matrix {
        val width = texture.width.toFloat()
        val height = texture.height.toFloat()
        val centerX = width / 2f
        val centerY = height / 2f
        val correctionRotation = BlindSpotSettings.normalizeCorrectionRotation(correction.rotation)
        val scaleX = correction.scaleX.coerceIn(
            BlindSpotSettings.MIN_CORRECTION_SCALE,
            BlindSpotSettings.MAX_CORRECTION_SCALE,
        )
        val scaleY = correction.scaleY.coerceIn(
            BlindSpotSettings.MIN_CORRECTION_SCALE,
            BlindSpotSettings.MAX_CORRECTION_SCALE,
        )
        val translateX = correction.translateX.coerceIn(
            BlindSpotSettings.MIN_CORRECTION_TRANSLATE,
            BlindSpotSettings.MAX_CORRECTION_TRANSLATE,
        )
        val translateY = correction.translateY.coerceIn(
            BlindSpotSettings.MIN_CORRECTION_TRANSLATE,
            BlindSpotSettings.MAX_CORRECTION_TRANSLATE,
        )
        val mirrorX = if (correction.mirrorH) -1f else 1f
        val mirrorY = if (correction.mirrorV) -1f else 1f
        return Matrix().apply {
            postScale(scaleX, scaleY, centerX, centerY)
            if (correctionRotation != 0f) postRotate(correctionRotation, centerX, centerY)
            postTranslate(translateX * width, translateY * height)

            if (correction.mirrorH || correction.mirrorV) postScale(mirrorX, mirrorY, centerX, centerY)
        }
    }
}
