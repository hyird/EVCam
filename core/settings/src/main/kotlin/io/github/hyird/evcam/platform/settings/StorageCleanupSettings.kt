package io.github.hyird.evcam.platform.settings

import android.content.Context
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.log.AppLog

object StorageCleanupSettings {
    const val MAX_RESERVED_SPACE_GB = SettingsSnapshot.MAX_RESERVED_SPACE_GB
    private const val GB_BYTES = 1024L * 1024L * 1024L

    fun reservedSpaceBytes(storage: SettingsSnapshot.Storage): Long = storage.reservedGb * GB_BYTES

    fun setReservedSpaceGb(context: Context, value: Int) {
        require(value in 0..MAX_RESERVED_SPACE_GB)
        context.settingsStore.update {
            it.copy(storage = it.storage.copy(reservedGb = value))
        }
        AppLog.i("StorageCleanupSettings", "reservedSpaceGb=$value")
    }
}
