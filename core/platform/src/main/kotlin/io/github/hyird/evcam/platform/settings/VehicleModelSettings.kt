package io.github.hyird.evcam.platform.settings

import android.content.Context
import android.content.SharedPreferences
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.domain.settings.SettingsSnapshot.CameraMapping
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.Preferences.Vehicle

object VehicleModelSettings {
    const val MODEL_CUSTOM = "custom"
    private val defaultMapping = CameraMapping(front = "0", back = "1", left = "2", right = "3")
    private val galaxyMapping = CameraMapping(front = "2", back = "1", left = "3", right = "0")
    private val defaultModel = SettingsSnapshot.Vehicle("galaxy_a7_2025", "银河A7(带智驾)", galaxyMapping)

    val models = listOf(
        SettingsSnapshot.Vehicle("galaxy_e5_2025", "银河E5", galaxyMapping),
        SettingsSnapshot.Vehicle(
            "xinghan_7_2026", "26款星舰7",
            CameraMapping(front = "3", back = "2", left = "4", right = "1"),
            detectFourCameraLayout = true,
        ),
        defaultModel,
        SettingsSnapshot.Vehicle(MODEL_CUSTOM, "自定义", defaultMapping),
    )

    fun getModelId(context: Context): String = selectedModel(Preferences.open(context)).id

    fun setModelId(context: Context, modelId: String) {
        require(models.any { it.id == modelId })
        Preferences.open(context).edit().putString(Vehicle.MODEL, modelId).apply()
        AppLog.i("VehicleModelSettings", "vehicleModel=$modelId")
    }

    internal fun getModel(context: Context): SettingsSnapshot.Vehicle {
        val prefs = Preferences.open(context)
        val model = selectedModel(prefs)
        return if (model.id == MODEL_CUSTOM) model.copy(mapping = customMapping(prefs)) else model
    }

    private fun selectedModel(prefs: SharedPreferences): SettingsSnapshot.Vehicle {
        val id = prefs.getString(Vehicle.MODEL, null)
        return models.firstOrNull { it.id == id } ?: defaultModel
    }

    fun getCustomMapping(context: Context): CameraMapping = customMapping(Preferences.open(context))

    private fun customMapping(prefs: SharedPreferences) = CameraMapping(
        front = prefs.getString(Vehicle.FRONT, null) ?: defaultMapping.front,
        back = prefs.getString(Vehicle.BACK, null) ?: defaultMapping.back,
        left = prefs.getString(Vehicle.LEFT, null) ?: defaultMapping.left,
        right = prefs.getString(Vehicle.RIGHT, null) ?: defaultMapping.right,
    )

    fun setCustomMapping(context: Context, mapping: CameraMapping) {
        Preferences.open(context).edit()
            .putString(Vehicle.FRONT, mapping.front)
            .putString(Vehicle.BACK, mapping.back)
            .putString(Vehicle.LEFT, mapping.left)
            .putString(Vehicle.RIGHT, mapping.right)
            .apply()
        AppLog.i("VehicleModelSettings", "customMapping=$mapping")
    }

    fun mappingSummary(context: Context): String {
        val model = getModel(context)
        return with(model.mapping) { "${model.label}\n前:$front 后:$back 左:$left 右:$right" }
    }
}
