package io.github.hyird.evcam.platform.storage

import android.content.Context
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.settings.settingsStore
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation

object StorageLocationSettings {
    fun setSelectedLocation(context: Context, location: StorageLocation) {
        context.settingsStore.update {
            it.copy(storage = it.storage.copy(location = location.name))
        }
    }

    internal fun rememberUsbPath(context: Context, checked: SettingsSnapshot.Storage, path: String?) {
        context.settingsStore.update {
            // An old probe must not replace a newer hint or a custom path selected while it ran.
            if (!checked.sameUsbPaths(it.storage)) it else it.copy(storage = it.storage.copy(detectedUsbPath = path))
        }
    }

    fun customUsbPath(context: Context): String? =
        context.settingsStore.current.storage.customUsbPath

    fun setCustomUsbPath(context: Context, path: String?) {
        val clean = path?.takeUnless { it.isBlank() }
        context.settingsStore.update {
            it.copy(storage = it.storage.copy(customUsbPath = clean))
        }
        UsbStorageDetector.clearCache()
    }
}
