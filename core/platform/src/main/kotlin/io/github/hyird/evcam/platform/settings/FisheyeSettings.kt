package io.github.hyird.evcam.platform.settings

import android.content.Context
import android.content.SharedPreferences
import io.github.hyird.evcam.domain.settings.FisheyeParams
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.Preferences.Fisheye.blindSpot
import io.github.hyird.evcam.platform.settings.Preferences.Fisheye.preview
import io.github.hyird.evcam.platform.settings.Preferences.FisheyeProfile

object FisheyeSettings {
    private const val TAG = "FisheyeSettings"

    fun isEnabled(context: Context): Boolean = Preferences.open(context).getBoolean(preview.enabled, false)

    fun isBlindSpotEnabled(context: Context): Boolean = Preferences.open(context).getBoolean(blindSpot.enabled, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        Preferences.open(context).edit().putBoolean(preview.enabled, enabled).apply()
        AppLog.i(TAG, "preview enabled=$enabled")
    }

    fun setBlindSpotEnabled(context: Context, enabled: Boolean) {
        Preferences.open(context).edit().putBoolean(blindSpot.enabled, enabled).apply()
        AppLog.i(TAG, "blind spot enabled=$enabled")
    }

    fun paramsForIndex(context: Context, index: Int): FisheyeParams =
        preview.cameras[index].read(Preferences.open(context)::getFloat)

    fun blindSpotParamsForIndex(context: Context, index: Int): FisheyeParams =
        blindSpot.cameras[index].read(Preferences.open(context)::getFloat)

    fun previewParams(context: Context) = preview.params(Preferences.open(context))

    fun blindSpotParams(context: Context) = blindSpot.params(Preferences.open(context))

    private fun FisheyeProfile.params(prefs: SharedPreferences) = cameras.map { it.read(prefs::getFloat) }

    internal fun config(context: Context): SettingsSnapshot.Fisheye {
        val prefs = Preferences.open(context)
        return SettingsSnapshot.Fisheye(
            enabled = prefs.getBoolean(preview.enabled, false),
            params = preview.params(prefs),
            blindSpotEnabled = prefs.getBoolean(blindSpot.enabled, false),
            blindSpotParams = blindSpot.params(prefs),
        )
    }

    fun setParams(context: Context, index: Int, params: FisheyeParams) =
        save(context, preview, index, params)

    fun setBlindSpotParams(context: Context, index: Int, params: FisheyeParams) =
        save(context, blindSpot, index, params)

    private fun save(context: Context, profile: FisheyeProfile, index: Int, params: FisheyeParams) {
        val editor = Preferences.open(context).edit()
        profile.cameras[index].write(params) { key, value -> editor.putFloat(key, value) }
        editor.apply()
    }

    fun applyAvm960Params(context: Context) = applyPreset(context, preview)

    fun applyBlindSpotAvm960Params(context: Context) = applyPreset(context, blindSpot)

    private fun applyPreset(context: Context, profile: FisheyeProfile) {
        val editor = Preferences.open(context).edit()
        profile.cameras.forEachIndexed { index, camera ->
            camera.write(FisheyeParams.avm960ForIndex(index)) { key, value -> editor.putFloat(key, value) }
        }
        editor.apply()
        AppLog.i(TAG, "applied AVM 960 OpenCV params")
    }

    fun resetAllParams(context: Context) = reset(context, preview)

    fun resetBlindSpotParams(context: Context) = reset(context, blindSpot)

    private fun reset(context: Context, profile: FisheyeProfile) {
        val editor = Preferences.open(context).edit()
        profile.resetParams { editor.remove(it) }
        editor.apply()
    }
}
