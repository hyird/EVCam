package io.github.hyird.evcam.permissions

internal fun hasAccessibilityService(services: String, pkg: String, serviceClass: String): Boolean =
    services.split(':').any {
        it == "$pkg/$serviceClass" || (serviceClass.startsWith("$pkg.") && it == "$pkg/${serviceClass.removePrefix(pkg)}")
    }

internal class AdbSpecialPermissionGrantHandler(
    private val packageName: String,
    private val adbClient: AdbShellConnection,
    private val serviceClass: String,
    private val log: (String) -> Unit,
    private val markSuccess: (String) -> Unit,
    private val markFailure: (String) -> Unit,
    private val isErrorResult: (String) -> Boolean,
) {
    fun handleAccessibilityService(userId: Int? = null) {
        val settings = if (userId == null) "settings" else "settings --user $userId"
        log("[无障碍服务]")
        try {
            val response = adbClient.executeShellCommand("$settings get secure enabled_accessibility_services")
            val current = response.trim()
            val emptyList = current == "null" || response == "\n" || response == "\r\n"
            // 只接受明确的空列表或组件列表，读取异常时保留原设置。
            if (!emptyList && !current.split(':').all { component.matches(it) }) {
                markFailure("  ✗ 无法读取无障碍服务列表")
                return
            }
            if (!hasAccessibilityService(current, packageName, serviceClass)) {
                val service = "$packageName/$serviceClass"
                val updated = if (emptyList) service else "$current:$service"
                val result = adbClient.executeShellCommand(
                    "$settings put secure enabled_accessibility_services '$updated'",
                ).trim()
                if (result.isNotEmpty()) {
                    markFailure("  ✗ $result")
                    return
                }
            }
            val enabled = adbClient.executeShellCommand("$settings get secure accessibility_enabled").trim()
            if (enabled == "1") {
                markSuccess("  ✓ 已启用")
                return
            }
            if (enabled != "0" && enabled != "null") {
                markFailure("  ✗ 无法读取无障碍开关")
                return
            }
            val result = adbClient.executeShellCommand("$settings put secure accessibility_enabled 1").trim()
            if (result.isEmpty()) markSuccess("  ✓ 成功") else markFailure("  ✗ $result")
        } catch (error: Exception) {
            markFailure("  ✗ ${error.message}")
        }
    }

    private val component = Regex("[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+")

    fun handleBatteryWhitelist() {
        log("[电池优化白名单]")
        val command = "dumpsys deviceidle whitelist +$packageName"
        log("  $ $command")
        try {
            val result = adbClient.executeShellCommand(command).trim()
            when {
                result.isEmpty() -> markSuccess("  ✓ 成功")
                result.lowercase().contains("added") || result.lowercase().contains("already") -> {
                    markSuccess("  ✓ $result")
                }
                isErrorResult(result) -> markFailure("  ✗ $result")
                else -> markSuccess("  → $result")
            }
        } catch (error: Exception) {
            markFailure("  ✗ ${error.message}")
        }
    }
}
