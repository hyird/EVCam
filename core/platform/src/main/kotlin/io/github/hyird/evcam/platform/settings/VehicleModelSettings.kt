package io.github.hyird.evcam.platform.settings

import android.content.Context
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.domain.settings.SettingsSnapshot.CameraMapping
import io.github.hyird.evcam.platform.log.AppLog

object VehicleModelSettings {
    const val MODEL_CUSTOM = SettingsSnapshot.MODEL_CUSTOM
    val models = SettingsSnapshot.vehicleModels

    fun getModelId(context: Context): String = getModel(context).id

    fun setModelId(context: Context, modelId: String) {
        require(models.any { it.id == modelId })
        SettingsStore.update(context) {
            it.copy(vehicle = it.vehicle.copy(modelId = modelId))
        }
        AppLog.i("VehicleModelSettings", "vehicleModel=$modelId")
    }

    fun getModel(context: Context): SettingsSnapshot.Vehicle =
        SettingsStore.current(context).vehicle.resolve()

    fun getCustomMapping(context: Context): CameraMapping =
        SettingsStore.current(context).vehicle.customMapping

    fun setCustomMapping(context: Context, mapping: CameraMapping) {
        SettingsStore.update(context) {
            it.copy(vehicle = it.vehicle.copy(customMapping = mapping))
        }
        AppLog.i("VehicleModelSettings", "customMapping=$mapping")
    }

    fun mappingSummary(context: Context): String {
        val model = getModel(context)
        return with(model.mapping) { "${model.label}\n前:$front 后:$back 左:$left 右:$right" }
    }
}
