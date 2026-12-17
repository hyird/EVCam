package io.github.hyird.evcam.platform.settings

import android.content.Context
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.log.AppLog

object BlindSpotSettings {
    const val DEFAULT_TURN_SIGNAL_PROP_ID = SettingsSnapshot.DEFAULT_TURN_SIGNAL_PROP_ID
    const val WINDOW_MODE_SYSTEM_SMALL_WINDOW = SettingsSnapshot.WINDOW_MODE_SYSTEM_SMALL_WINDOW
    const val WINDOW_MODE_FLOATING_OVERLAY = SettingsSnapshot.WINDOW_MODE_FLOATING_OVERLAY
    const val LEFT_VALUE = SettingsSnapshot.LEFT_TURN_VALUE
    const val RIGHT_VALUE = SettingsSnapshot.RIGHT_TURN_VALUE
    const val OFF_VALUE = SettingsSnapshot.OFF_TURN_VALUE
    const val MIN_HIDE_DELAY_SECONDS = SettingsSnapshot.MIN_HIDE_DELAY_SECONDS
    const val MAX_HIDE_DELAY_SECONDS = SettingsSnapshot.MAX_HIDE_DELAY_SECONDS
    const val MIN_CORRECTION_SCALE = 0.05f
    const val MAX_CORRECTION_SCALE = 6.0f
    const val MIN_CORRECTION_TRANSLATE = -6.0f
    const val MAX_CORRECTION_TRANSLATE = 6.0f
    const val MIN_CORRECTION_ROTATION = -360.0f
    const val MAX_CORRECTION_ROTATION = 360.0f

    fun configureSignal(context: Context, enabled: Boolean, propId: Int) {
        SettingsStore.update(context) {
            it.copy(blindSpot = it.blindSpot.copy(enabled = enabled, turnSignalPropId = propId))
        }
        AppLog.i("BlindSpotSettings", "enabled=$enabled turnSignalPropId=$propId")
    }

    fun setWindowMode(context: Context, mode: String) {
        val normalized = if (mode == WINDOW_MODE_FLOATING_OVERLAY) mode else WINDOW_MODE_SYSTEM_SMALL_WINDOW
        SettingsStore.update(context) { it.copy(blindSpot = it.blindSpot.copy(windowMode = normalized)) }
        AppLog.i("BlindSpotSettings", "windowMode=$normalized")
    }

    fun setCorrectionEnabled(context: Context, enabled: Boolean) {
        SettingsStore.update(context) { it.copy(blindSpot = it.blindSpot.copy(correctionEnabled = enabled)) }
    }

    fun setOverlayBounds(context: Context, side: String, x: Int, y: Int, width: Int, height: Int) {
        val bounds = SettingsSnapshot.BlindSpotOverlay(x, y, width, height)
        SettingsStore.update(context) { it.copy(blindSpot = it.blindSpot.withOverlay(side, bounds)) }
    }

    fun updateCorrection(context: Context, side: String, transform: (BlindSpotCorrection) -> BlindSpotCorrection) {
        SettingsStore.update(context) {
            val next = sanitize(transform(it.blindSpot.correctionFor(side)))
            it.copy(blindSpot = it.blindSpot.withCorrection(side, next))
        }
    }

    private fun sanitize(correction: BlindSpotCorrection) =
        BlindSpotCorrection(
            scaleX = correction.scaleX.coerceIn(MIN_CORRECTION_SCALE, MAX_CORRECTION_SCALE),
            scaleY = correction.scaleY.coerceIn(MIN_CORRECTION_SCALE, MAX_CORRECTION_SCALE),
            translateX = correction.translateX.coerceIn(MIN_CORRECTION_TRANSLATE, MAX_CORRECTION_TRANSLATE),
            translateY = correction.translateY.coerceIn(MIN_CORRECTION_TRANSLATE, MAX_CORRECTION_TRANSLATE),
            rotation = normalizeCorrectionRotation(correction.rotation),
            mirrorH = correction.mirrorH,
            mirrorV = correction.mirrorV,
        )

    fun setHideDelaySeconds(context: Context, seconds: Int) {
        val clamped = seconds.coerceIn(MIN_HIDE_DELAY_SECONDS, MAX_HIDE_DELAY_SECONDS)
        SettingsStore.update(context) { it.copy(blindSpot = it.blindSpot.copy(hideDelaySeconds = clamped)) }
    }

    fun setSecondaryDisplayRotation(context: Context, rotation: Int) {
        val normalized = Math.floorMod(rotation, 360)
        SettingsStore.update(context) {
            it.copy(blindSpot = it.blindSpot.copy(secondaryDisplay = it.blindSpot.secondaryDisplay.copy(rotation = normalized)))
        }
    }

    fun setSecondaryDisplayBorderEnabled(context: Context, enabled: Boolean) {
        SettingsStore.update(context) {
            it.copy(blindSpot = it.blindSpot.copy(secondaryDisplay = it.blindSpot.secondaryDisplay.copy(showBorder = enabled)))
        }
    }

    fun normalizeCorrectionRotation(rotation: Float): Float =
        if (rotation in MIN_CORRECTION_ROTATION..MAX_CORRECTION_ROTATION) rotation else ((rotation % 360f) + 360f) % 360f
}
