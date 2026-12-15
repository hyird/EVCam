package io.github.hyird.evcam.platform.settings

import android.content.Context
import io.github.hyird.evcam.domain.settings.FisheyeParams
import io.github.hyird.evcam.platform.log.AppLog

object FisheyeSettings {
    private const val TAG = "FisheyeSettings"

    fun isEnabled(context: Context): Boolean = SettingsStore.current(context).fisheye.enabled

    fun isBlindSpotEnabled(context: Context): Boolean = SettingsStore.current(context).fisheye.blindSpotEnabled

    fun setEnabled(context: Context, enabled: Boolean) {
        SettingsStore.update(context) { it.copy(fisheye = it.fisheye.copy(enabled = enabled)) }
        AppLog.i(TAG, "preview enabled=$enabled")
    }

    fun setBlindSpotEnabled(context: Context, enabled: Boolean) {
        SettingsStore.update(context) { it.copy(fisheye = it.fisheye.copy(blindSpotEnabled = enabled)) }
        AppLog.i(TAG, "blind spot enabled=$enabled")
    }

    fun paramsForIndex(context: Context, index: Int): FisheyeParams =
        SettingsStore.current(context).fisheye.paramsForIndex(index)

    fun blindSpotParamsForIndex(context: Context, index: Int): FisheyeParams =
        SettingsStore.current(context).fisheye.blindSpotParamsForIndex(index)

    fun setParams(context: Context, index: Int, params: FisheyeParams) {
        SettingsStore.update(context) { it.copy(fisheye = it.fisheye.withPreviewParam(index, params)) }
    }

    fun setBlindSpotParams(context: Context, index: Int, params: FisheyeParams) {
        SettingsStore.update(context) { it.copy(fisheye = it.fisheye.withBlindSpotParam(index, params)) }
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
