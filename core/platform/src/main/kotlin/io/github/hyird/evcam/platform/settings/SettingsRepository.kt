package io.github.hyird.evcam.platform.settings

import android.content.Context
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import kotlinx.coroutines.flow.StateFlow

object SettingsRepository {
    fun flow(context: Context): StateFlow<SettingsSnapshot.All> = SettingsStore.flow(context)

    fun snapshot(context: Context): SettingsSnapshot.All = SettingsStore.current(context)

    fun vehicleConfig(context: Context): SettingsSnapshot.Vehicle =
        SettingsStore.current(context).vehicle.resolve()

    fun recordingSettings(context: Context): SettingsSnapshot.Recording =
        SettingsStore.current(context).recording

    fun fisheyeConfig(context: Context): SettingsSnapshot.Fisheye =
        SettingsStore.current(context).fisheye

    fun avoidanceConfig(context: Context): SettingsSnapshot.Avoidance =
        SettingsStore.current(context).avoidance

    fun blindSpotConfig(context: Context): SettingsSnapshot.BlindSpot =
        SettingsStore.current(context).blindSpot

    fun blindSpotOverlayConfig(
        context: Context,
        side: String,
        defaultX: Int,
        defaultY: Int,
        defaultWidth: Int,
        defaultHeight: Int,
    ): SettingsSnapshot.BlindSpotOverlay =
        SettingsStore.current(context).blindSpot.overlayFor(side)
            ?: SettingsSnapshot.BlindSpotOverlay(defaultX, defaultY, defaultWidth, defaultHeight)

    fun customKeyConfig(context: Context): SettingsSnapshot.CustomKey =
        SettingsStore.current(context).customKey

    fun startupPolicy(context: Context): SettingsSnapshot.Startup =
        SettingsStore.current(context).startup
}
