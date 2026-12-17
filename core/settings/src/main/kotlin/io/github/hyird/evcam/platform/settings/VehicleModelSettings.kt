package io.github.hyird.evcam.platform.settings

import android.content.Context
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.domain.settings.SettingsSnapshot.CameraMapping
import io.github.hyird.evcam.platform.log.AppLog

object VehicleModelSettings {
    fun setModelId(context: Context, modelId: String) {
        require(SettingsSnapshot.vehicleModels.any { it.id == modelId })
        SettingsStore.update(context) {
            it.copy(vehicle = it.vehicle.copy(modelId = modelId))
        }
        AppLog.i("VehicleModelSettings", "vehicleModel=$modelId")
    }

    fun setCustomMapping(context: Context, mapping: CameraMapping) {
        SettingsStore.update(context) {
            it.copy(vehicle = it.vehicle.copy(customMapping = mapping))
        }
        AppLog.i("VehicleModelSettings", "customMapping=$mapping")
    }
}
