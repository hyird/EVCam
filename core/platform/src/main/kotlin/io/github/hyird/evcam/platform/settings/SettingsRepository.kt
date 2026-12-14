package io.github.hyird.evcam.platform.settings

import android.content.Context
import android.util.Size
import io.github.hyird.evcam.domain.settings.SettingsSnapshot

object SettingsRepository {
    fun vehicleConfig(context: Context) = VehicleModelSettings.getModel(context)

    suspend fun recordingConfig(context: Context, available: List<Size>? = null) =
        RecordingSettings.config(context, available)

    fun fisheyeConfig(context: Context) = FisheyeSettings.config(context)

    fun avoidanceConfig(context: Context) = AvoidanceSettings.config(context)

    fun blindSpotConfig(context: Context) = BlindSpotSettings.config(context)

    fun blindSpotOverlayConfig(
        context: Context,
        side: String,
        defaultX: Int,
        defaultY: Int,
        defaultWidth: Int,
        defaultHeight: Int,
    ) = BlindSpotSettings.overlayConfig(context, side, defaultX, defaultY, defaultWidth, defaultHeight)

    fun customKeyConfig(context: Context) = SettingsSnapshot.CustomKey(
        enabled = CustomKeySettings.isEnabled(context),
        buttonPropId = CustomKeySettings.buttonPropId(context),
    )

    fun startupPolicy(context: Context) = SettingsSnapshot.Startup(
        autoStartOnBoot = StartupSettings.isAutoStartOnBoot(context),
        autoStartRecording = StartupSettings.isAutoStartRecording(context),
    )
}
