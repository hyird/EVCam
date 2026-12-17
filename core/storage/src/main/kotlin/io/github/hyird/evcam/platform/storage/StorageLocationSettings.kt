package io.github.hyird.evcam.platform.storage

import android.content.Context
import io.github.hyird.evcam.platform.settings.SettingsStore
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation

object StorageLocationSettings {
    fun selectedLocation(context: Context): StorageLocation {
        val name = SettingsStore.current(context).storage.location
        return StorageLocation.entries.firstOrNull { it.name == name } ?: StorageLocation.INTERNAL
    }

    fun setSelectedLocation(context: Context, location: StorageLocation) {
        SettingsStore.update(context) {
            it.copy(storage = it.storage.copy(location = location.name))
        }
    }

    fun lastDetectedUsbPath(context: Context): String? =
        SettingsStore.current(context).storage.detectedUsbPath

    fun setLastDetectedUsbPath(context: Context, path: String?) {
        val clean = path?.takeUnless { it.isBlank() }
        SettingsStore.update(context) {
            it.copy(storage = it.storage.copy(detectedUsbPath = clean))
        }
    }

    fun customUsbPath(context: Context): String? =
        SettingsStore.current(context).storage.customUsbPath

    fun setCustomUsbPath(context: Context, path: String?) {
        val clean = path?.takeUnless { it.isBlank() }
        SettingsStore.update(context) {
            it.copy(storage = it.storage.copy(customUsbPath = clean))
        }
        UsbStorageDetector.clearCache()
    }
}
