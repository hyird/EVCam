package io.github.hyird.evcam.platform.settings

import android.content.Context
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.Preferences.Storage
import io.github.hyird.evcam.platform.storage.StoragePathHelper

object StorageCleanupSettings {
    const val MAX_RESERVED_SPACE_GB = 1024
    private const val DEFAULT_RESERVED_SPACE_GB = 3
    private const val GB_BYTES = 1024L * 1024L * 1024L

    fun reservedSpaceGb(context: Context): Int =
        Preferences.open(context).getInt(Storage.RESERVED_GB, DEFAULT_RESERVED_SPACE_GB)

    fun reservedSpaceBytes(context: Context): Long = reservedSpaceGb(context) * GB_BYTES

    fun setReservedSpaceGb(context: Context, value: Int) {
        require(value in 0..MAX_RESERVED_SPACE_GB)
        Preferences.open(context).edit().putInt(Storage.RESERVED_GB, value).apply()
        AppLog.i("StorageCleanupSettings", "reservedSpaceGb=$value")
    }

    fun summary(context: Context): String {
        val gb = reservedSpaceGb(context)
        val cleanup = if (gb == 0) "关闭滚动覆盖，空间不足时停止写入" else
            "预留 ${gb} GiB 和下一段所需空间，仅滚动清理最早的未锁定录像"
        return "$cleanup\n${StoragePathHelper.storageSummary(context)}"
    }
}
