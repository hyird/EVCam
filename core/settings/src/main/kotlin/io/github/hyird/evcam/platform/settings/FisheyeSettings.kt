package io.github.hyird.evcam.platform.settings

import android.content.Context
import io.github.hyird.evcam.platform.log.AppLog

object FisheyeSettings {
    private const val TAG = "FisheyeSettings"

    fun setEnabled(context: Context, enabled: Boolean) {
        SettingsStore.update(context) { it.copy(fisheye = it.fisheye.copy(enabled = enabled)) }
        AppLog.i(TAG, "preview enabled=$enabled")
    }

    fun setBlindSpotEnabled(context: Context, enabled: Boolean) {
        SettingsStore.update(context) { it.copy(fisheye = it.fisheye.copy(blindSpotEnabled = enabled)) }
        AppLog.i(TAG, "blind spot enabled=$enabled")
    }

    fun applyAvm960Params(context: Context) {
        SettingsStore.update(context) { it.copy(fisheye = it.fisheye.applyPreviewAvm960()) }
        AppLog.i(TAG, "applied AVM 960 OpenCV params")
    }

    fun applyBlindSpotAvm960Params(context: Context) {
        SettingsStore.update(context) { it.copy(fisheye = it.fisheye.applyBlindSpotAvm960()) }
        AppLog.i(TAG, "applied blind spot AVM 960 OpenCV params")
    }

    fun resetAllParams(context: Context) {
        SettingsStore.update(context) { it.copy(fisheye = it.fisheye.resetPreviewParams()) }
    }

    fun resetBlindSpotParams(context: Context) {
        SettingsStore.update(context) { it.copy(fisheye = it.fisheye.resetBlindSpotParams()) }
    }
}
