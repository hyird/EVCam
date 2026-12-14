package io.github.hyird.evcam.platform.storage

import android.content.Context
import io.github.hyird.evcam.platform.settings.Preferences
import io.github.hyird.evcam.platform.settings.Preferences.Storage
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation

object StorageLocationSettings {
    fun selectedLocation(context: Context): StorageLocation {
        val name = Preferences.open(context).getString(Storage.LOCATION, null)
        return StorageLocation.entries.firstOrNull { it.name == name } ?: StorageLocation.INTERNAL
    }

    fun setSelectedLocation(context: Context, location: StorageLocation) {
        Preferences.open(context).edit().putString(Storage.LOCATION, location.name).apply()
    }

    fun lastDetectedUsbPath(context: Context): String? =
        Preferences.open(context).getString(Storage.DETECTED_USB_PATH, null)

    fun setLastDetectedUsbPath(context: Context, path: String?) {
        Preferences.open(context).edit().putString(Storage.DETECTED_USB_PATH, path?.takeUnless { it.isBlank() }).apply()
    }

    fun customUsbPath(context: Context): String? =
        Preferences.open(context).getString(Storage.CUSTOM_USB_PATH, null)

    fun setCustomUsbPath(context: Context, path: String?) {
        Preferences.open(context).edit().putString(Storage.CUSTOM_USB_PATH, path?.takeUnless { it.isBlank() }).apply()
    }
}
