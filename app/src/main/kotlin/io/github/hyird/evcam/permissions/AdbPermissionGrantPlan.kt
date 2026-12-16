package io.github.hyird.evcam.permissions

internal enum class AppPermission { CAMERA, MEDIA, NOTIFICATIONS, ALL_FILES, OVERLAY, USAGE_STATS, BATTERY, ACCESSIBILITY }

internal data class AdbPermissionCommand(
    val description: String,
    val shellCommand: String,
)

internal object AdbPermissionGrantPlan {
    fun build(
        packageName: String,
        sdk: Int,
        userId: Int? = null,
        missing: Set<AppPermission> = AppPermission.entries.toSet(),
        includeReadLogs: Boolean = userId == null,
    ): List<AdbPermissionCommand> = buildList {
        val target = if (userId == null) packageName else "--user $userId $packageName"
        fun grant(label: String, permission: String) {
            add(AdbPermissionCommand(label, "pm grant $target android.permission.$permission"))
        }
        fun allow(label: String, op: String) {
            add(AdbPermissionCommand(label, "appops set $target $op allow"))
        }

        if (AppPermission.CAMERA in missing) grant("相机权限", "CAMERA")
        if (AppPermission.MEDIA in missing) {
            if (sdk >= 33) {
                grant("媒体视频权限", "READ_MEDIA_VIDEO")
                grant("媒体图片权限", "READ_MEDIA_IMAGES")
                if (sdk >= 34) grant("媒体选择权限", "READ_MEDIA_VISUAL_USER_SELECTED")
            } else {
                grant("读取存储权限", "READ_EXTERNAL_STORAGE")
            }
        }
        // 日志读取仅由用户在权限页手动发起。
        if (includeReadLogs) grant("日志读取权限", "READ_LOGS")
        if (sdk >= 33 && AppPermission.NOTIFICATIONS in missing) grant("通知权限", "POST_NOTIFICATIONS")
        if (AppPermission.OVERLAY in missing) allow("悬浮窗权限", "SYSTEM_ALERT_WINDOW")
        if (AppPermission.ALL_FILES in missing) allow("所有文件访问权限", "MANAGE_EXTERNAL_STORAGE")
        if (AppPermission.USAGE_STATS in missing) allow("使用情况访问权限", "android:get_usage_stats")
    }
}
