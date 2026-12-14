package io.github.hyird.evcam.platform.settings

import android.content.Context
import android.content.SharedPreferences
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.Preferences.BlindSpot
import io.github.hyird.evcam.platform.settings.Preferences.SecondaryDisplay
import io.github.hyird.evcam.platform.settings.Preferences.open

object BlindSpotSettings {
    const val DEFAULT_TURN_SIGNAL_PROP_ID = 557875254
    const val WINDOW_MODE_SYSTEM_SMALL_WINDOW = "system_small_window"
    const val WINDOW_MODE_FLOATING_OVERLAY = "floating_overlay"
    const val LEFT_VALUE = 1
    const val RIGHT_VALUE = 2
    const val OFF_VALUE = 0
    private const val DEFAULT_HIDE_DELAY_SECONDS = 1
    const val MIN_HIDE_DELAY_SECONDS = 1
    const val MAX_HIDE_DELAY_SECONDS = 20
    const val MIN_CORRECTION_SCALE = 0.05f
    const val MAX_CORRECTION_SCALE = 6.0f
    const val MIN_CORRECTION_TRANSLATE = -6.0f
    const val MAX_CORRECTION_TRANSLATE = 6.0f
    const val MIN_CORRECTION_ROTATION = -360.0f
    const val MAX_CORRECTION_ROTATION = 360.0f

    private val defaultCorrection = BlindSpotCorrection()
    private val defaultDisplay = SettingsSnapshot.SecondaryDisplay()

    private val SharedPreferences.enabled get() = getBoolean(BlindSpot.ENABLED, false)
    private val SharedPreferences.signalId get() = getInt(BlindSpot.SIGNAL_PROPERTY, DEFAULT_TURN_SIGNAL_PROP_ID)
    private val SharedPreferences.correctionEnabled get() = getBoolean(BlindSpot.CORRECTION_ENABLED, false)
    private val SharedPreferences.mode get() = getString(BlindSpot.WINDOW_MODE, null) ?: WINDOW_MODE_SYSTEM_SMALL_WINDOW
    private val SharedPreferences.delaySeconds get() = getInt(BlindSpot.HIDE_DELAY, DEFAULT_HIDE_DELAY_SECONDS)
    private val SharedPreferences.displayEnabled get() = getBoolean(SecondaryDisplay.ENABLED, defaultDisplay.enabled)
    private val SharedPreferences.displayId get() = getInt(SecondaryDisplay.ID, defaultDisplay.displayId)
    private val SharedPreferences.displayRotation get() = getInt(SecondaryDisplay.ROTATION, defaultDisplay.rotation)
    private val SharedPreferences.displayX get() = getInt(SecondaryDisplay.X, defaultDisplay.x)
    private val SharedPreferences.displayY get() = getInt(SecondaryDisplay.Y, defaultDisplay.y)
    private val SharedPreferences.displayWidth get() = getInt(SecondaryDisplay.WIDTH, defaultDisplay.width)
    private val SharedPreferences.displayHeight get() = getInt(SecondaryDisplay.HEIGHT, defaultDisplay.height)
    private val SharedPreferences.displayBorder get() = getBoolean(SecondaryDisplay.BORDER, defaultDisplay.showBorder)

    internal fun config(context: Context) = with(open(context)) {
        SettingsSnapshot.BlindSpot(
            enabled = enabled,
            turnSignalPropId = signalId,
            correctionEnabled = correctionEnabled,
            windowMode = mode,
            leftValue = LEFT_VALUE,
            rightValue = RIGHT_VALUE,
            offValue = OFF_VALUE,
            hideDelayMs = delaySeconds * 1_000L,
            secondaryDisplay = SettingsSnapshot.SecondaryDisplay(
                enabled = displayEnabled,
                displayId = displayId,
                rotation = displayRotation,
                x = displayX,
                y = displayY,
                width = displayWidth,
                height = displayHeight,
                showBorder = displayBorder,
            ),
        )
    }

    fun isEnabled(context: Context): Boolean = open(context).enabled

    fun setEnabled(context: Context, enabled: Boolean) {
        open(context).edit().putBoolean(BlindSpot.ENABLED, enabled).apply()
        AppLog.i("BlindSpotSettings", "enabled=$enabled")
    }

    fun turnSignalPropId(context: Context): Int = open(context).signalId

    fun setTurnSignalPropId(context: Context, propId: Int) {
        open(context).edit().putInt(BlindSpot.SIGNAL_PROPERTY, propId).apply()
        AppLog.i("BlindSpotSettings", "turnSignalPropId=$propId")
    }

    fun windowMode(context: Context): String = open(context).mode

    fun setWindowMode(context: Context, mode: String) {
        val normalized = if (mode == WINDOW_MODE_FLOATING_OVERLAY) mode else WINDOW_MODE_SYSTEM_SMALL_WINDOW
        open(context).edit().putString(BlindSpot.WINDOW_MODE, normalized).apply()
        AppLog.i("BlindSpotSettings", "windowMode=$normalized")
    }

    fun isCorrectionEnabled(context: Context): Boolean = open(context).correctionEnabled

    fun setCorrectionEnabled(context: Context, enabled: Boolean) {
        open(context).edit().putBoolean(BlindSpot.CORRECTION_ENABLED, enabled).apply()
    }

    fun correction(context: Context, side: String): BlindSpotCorrection =
        readCorrection(open(context), BlindSpot.side(side))

    fun previewCorrection(context: Context, side: String): BlindSpotCorrection {
        val prefs = open(context)
        return if (prefs.correctionEnabled) readCorrection(prefs, BlindSpot.side(side)) else defaultCorrection
    }

    private fun readCorrection(prefs: SharedPreferences, keys: BlindSpot.Side) = BlindSpotCorrection(
        scaleX = prefs.getFloat(keys.scaleX, defaultCorrection.scaleX),
        scaleY = prefs.getFloat(keys.scaleY, defaultCorrection.scaleY),
        translateX = prefs.getFloat(keys.translateX, defaultCorrection.translateX),
        translateY = prefs.getFloat(keys.translateY, defaultCorrection.translateY),
        rotation = prefs.getFloat(keys.rotation, defaultCorrection.rotation),
        mirrorH = prefs.getBoolean(keys.mirrorH, defaultCorrection.mirrorH),
        mirrorV = prefs.getBoolean(keys.mirrorV, defaultCorrection.mirrorV),
    )

    internal fun overlayConfig(
        context: Context,
        side: String,
        defaultX: Int,
        defaultY: Int,
        defaultWidth: Int,
        defaultHeight: Int,
    ): SettingsSnapshot.BlindSpotOverlay {
        val prefs = open(context)
        val keys = BlindSpot.side(side)
        return SettingsSnapshot.BlindSpotOverlay(
            x = prefs.getInt(keys.x, defaultX),
            y = prefs.getInt(keys.y, defaultY),
            width = prefs.getInt(keys.width, defaultWidth),
            height = prefs.getInt(keys.height, defaultHeight),
        )
    }

    fun setOverlayBounds(context: Context, side: String, x: Int, y: Int, width: Int, height: Int) {
        val keys = BlindSpot.side(side)
        open(context).edit()
            .putInt(keys.x, x)
            .putInt(keys.y, y)
            .putInt(keys.width, width)
            .putInt(keys.height, height)
            .apply()
    }

    fun setCorrection(context: Context, side: String, correction: BlindSpotCorrection) {
        val keys = BlindSpot.side(side)
        open(context).edit()
            .putFloat(keys.scaleX, correction.scaleX.coerceIn(MIN_CORRECTION_SCALE, MAX_CORRECTION_SCALE))
            .putFloat(keys.scaleY, correction.scaleY.coerceIn(MIN_CORRECTION_SCALE, MAX_CORRECTION_SCALE))
            .putFloat(keys.translateX, correction.translateX.coerceIn(MIN_CORRECTION_TRANSLATE, MAX_CORRECTION_TRANSLATE))
            .putFloat(keys.translateY, correction.translateY.coerceIn(MIN_CORRECTION_TRANSLATE, MAX_CORRECTION_TRANSLATE))
            .putFloat(keys.rotation, normalizeCorrectionRotation(correction.rotation))
            .putBoolean(keys.mirrorH, correction.mirrorH)
            .putBoolean(keys.mirrorV, correction.mirrorV)
            .apply()
    }

    fun resetAllCorrections(context: Context) {
        val editor = open(context).edit()
        BlindSpot.side("left").resetCorrection { editor.remove(it) }
        BlindSpot.side("right").resetCorrection { editor.remove(it) }
        editor.apply()
    }

    fun hideDelaySeconds(context: Context): Int = open(context).delaySeconds

    fun setHideDelaySeconds(context: Context, seconds: Int) {
        val clamped = seconds.coerceIn(MIN_HIDE_DELAY_SECONDS, MAX_HIDE_DELAY_SECONDS)
        open(context).edit().putInt(BlindSpot.HIDE_DELAY, clamped).apply()
    }

    fun isSecondaryDisplayEnabled(context: Context): Boolean = open(context).displayEnabled

    fun setSecondaryDisplayEnabled(context: Context, enabled: Boolean) {
        open(context).edit().putBoolean(SecondaryDisplay.ENABLED, enabled).apply()
    }

    fun secondaryDisplayId(context: Context): Int = open(context).displayId

    fun setSecondaryDisplayId(context: Context, id: Int) {
        open(context).edit().putInt(SecondaryDisplay.ID, id).apply()
    }

    fun secondaryDisplayRotation(context: Context): Int = open(context).displayRotation

    fun setSecondaryDisplayRotation(context: Context, rotation: Int) {
        open(context).edit().putInt(SecondaryDisplay.ROTATION, Math.floorMod(rotation, 360)).apply()
    }

    fun secondaryDisplayX(context: Context): Int = open(context).displayX
    fun secondaryDisplayY(context: Context): Int = open(context).displayY
    fun secondaryDisplayWidth(context: Context): Int = open(context).displayWidth
    fun secondaryDisplayHeight(context: Context): Int = open(context).displayHeight

    fun setSecondaryDisplayBounds(context: Context, x: Int, y: Int, width: Int, height: Int) {
        open(context).edit()
            .putInt(SecondaryDisplay.X, x)
            .putInt(SecondaryDisplay.Y, y)
            .putInt(SecondaryDisplay.WIDTH, width)
            .putInt(SecondaryDisplay.HEIGHT, height)
            .apply()
    }

    fun isSecondaryDisplayBorderEnabled(context: Context): Boolean = open(context).displayBorder

    fun setSecondaryDisplayBorderEnabled(context: Context, enabled: Boolean) {
        open(context).edit().putBoolean(SecondaryDisplay.BORDER, enabled).apply()
    }

    fun normalizeCorrectionRotation(rotation: Float): Float =
        if (rotation in MIN_CORRECTION_ROTATION..MAX_CORRECTION_ROTATION) rotation else ((rotation % 360f) + 360f) % 360f
}
