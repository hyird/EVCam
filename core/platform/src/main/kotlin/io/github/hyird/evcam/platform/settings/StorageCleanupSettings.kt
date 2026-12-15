package io.github.hyird.evcam.platform.settings

import android.content.Context
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.storage.StoragePathHelper

object StorageCleanupSettings {
    const val MAX_RESERVED_SPACE_GB = SettingsSnapshot.MAX_RESERVED_SPACE_GB
    private const val GB_BYTES = 1024L * 1024L * 1024L

    fun reservedSpaceGb(context: Context): Int =
        SettingsStore.current(context).storage.reservedGb

    fun reservedSpaceBytes(context: Context): Long = reservedSpaceGb(context) * GB_BYTES

    fun setReservedSpaceGb(context: Context, value: Int) {
        require(value in 0..MAX_RESERVED_SPACE_GB)
        SettingsStore.update(context) {
            it.copy(storage = it.storage.copy(reservedGb = value))
        }
        AppLog.i("StorageCleanupSettings", "reservedSpaceGb=$value")
    }

    fun summary(context: Context): String {
        val gb = reservedSpaceGb(context)
        val cleanup = if (gb == 0) "关闭滚动覆盖，空间不足时停止写入" else
            "预留 ${gb} GiB 和下一段所需空间，仅滚动清理最早的未锁定录像"
        return "$cleanup\n${StoragePathHelper.storageSummary(context)}"
    }
}
