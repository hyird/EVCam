package io.github.hyird.evcam.service

import android.content.Context
import io.github.hyird.evcam.domain.settings.SettingsCategory
import io.github.hyird.evcam.media.camera.CameraEngine
import io.github.hyird.evcam.platform.settings.SettingsRepository
import io.github.hyird.evcam.platform.vehicle.VehicleSignals
import io.github.hyird.evcam.service.avoidance.AvoidanceController
import io.github.hyird.evcam.service.keepalive.KeepAliveOrchestrator
import io.github.hyird.evcam.service.preview.BlindSpotController

internal class SettingsRuntimeCoordinator(
    private val context: Context,
    private val engine: CameraEngine,
    private val blindSpot: BlindSpotController,
    private val signals: VehicleSignals,
    private val avoidance: AvoidanceController,
    private val keepAlive: KeepAliveOrchestrator,
    private val onAutoRecordingChanged: (Boolean) -> Unit,
) {
    fun refreshVehicleSignals() = signals.configure(blindSpot.config, SettingsRepository.customKeyConfig(context))

    fun onSettingsChanged(category: SettingsCategory) = when (category) {
        SettingsCategory.STARTUP -> {
            onAutoRecordingChanged(SettingsRepository.startupPolicy(context).autoStartRecording)
            keepAlive.refresh()
        }
        SettingsCategory.RECORDING -> engine.reloadRecording()
        SettingsCategory.STORAGE -> engine.reloadStorage()
        SettingsCategory.VEHICLE -> engine.reloadCameras()
        SettingsCategory.FISHEYE -> engine.applyFisheyeSettings()
        SettingsCategory.BLIND_SPOT -> updateBlindSpot()
        SettingsCategory.CUSTOM_KEY -> refreshVehicleSignals()
        SettingsCategory.AVOIDANCE -> avoidance.updateConfig(SettingsRepository.avoidanceConfig(context))
    }

    private fun updateBlindSpot() {
        val old = blindSpot.config
        val next = SettingsRepository.blindSpotConfig(context)
        blindSpot.updateConfig(next)
        if (old.enabled != next.enabled || old.turnSignalPropId != next.turnSignalPropId ||
            old.leftValue != next.leftValue || old.rightValue != next.rightValue || old.offValue != next.offValue
        ) refreshVehicleSignals()
    }
}
