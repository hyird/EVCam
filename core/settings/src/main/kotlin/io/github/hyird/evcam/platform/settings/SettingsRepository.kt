package io.github.hyird.evcam.platform.settings

import android.content.Context
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import kotlinx.coroutines.flow.StateFlow

object SettingsRepository {
    fun flow(context: Context): StateFlow<SettingsSnapshot.All> = context.settingsStore.flow

    fun snapshot(context: Context): SettingsSnapshot.All = context.settingsStore.current

    fun fisheyeConfig(context: Context): SettingsSnapshot.Fisheye =
        snapshot(context).fisheye

    fun avoidanceConfig(context: Context): SettingsSnapshot.Avoidance =
        snapshot(context).avoidance

    fun blindSpotConfig(context: Context): SettingsSnapshot.BlindSpot =
        snapshot(context).blindSpot

    fun blindSpotOverlayConfig(
        context: Context,
        side: String,
        defaultX: Int,
        defaultY: Int,
        defaultWidth: Int,
        defaultHeight: Int,
    ): SettingsSnapshot.BlindSpotOverlay =
        snapshot(context).blindSpot.overlayFor(side)
            ?: SettingsSnapshot.BlindSpotOverlay(defaultX, defaultY, defaultWidth, defaultHeight)

    fun customKeyConfig(context: Context): SettingsSnapshot.CustomKey =
        snapshot(context).customKey

    fun startupPolicy(context: Context): SettingsSnapshot.Startup =
        snapshot(context).startup
}
