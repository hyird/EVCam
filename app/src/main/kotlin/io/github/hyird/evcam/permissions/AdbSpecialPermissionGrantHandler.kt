package io.github.hyird.evcam.permissions

internal fun isTargetAccessibilityComponent(entry: String, pkg: String, serviceClass: String): Boolean =
    entry == "$pkg/$serviceClass" ||
        (serviceClass.startsWith("$pkg.") && entry == "$pkg/${serviceClass.removePrefix(pkg)}")

internal fun hasAccessibilityService(services: String, pkg: String, serviceClass: String): Boolean =
    services.split(':').any { isTargetAccessibilityComponent(it, pkg, serviceClass) }

internal class AdbSpecialPermissionGrantHandler(
    private val packageName: String,
    private val adbClient: AdbShellConnection,
    private val serviceClass: String,
    private val log: (String) -> Unit,
    private val markSuccess: (String) -> Unit,
    private val markFailure: (String) -> Unit,
    private val isErrorResult: (String) -> Boolean,
    private val onAccessibilityApplied: () -> Unit = {},
) {
    fun handleAccessibilityService(userId: Int? = null, forceRebind: Boolean = false) {
        val settings = if (userId == null) "settings" else "settings --user $userId"
        val service = "$packageName/$serviceClass"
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
            val alreadyListed = !emptyList && hasAccessibilityService(current, packageName, serviceClass)
            if (!alreadyListed) {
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
                if (alreadyListed && forceRebind) {
                    rebindExistingService(settings, current, service)
                } else {
                    onAccessibilityApplied()
                    markSuccess("  ✓ 已启用")
                }
                return
            }
            if (enabled != "0" && enabled != "null") {
                markFailure("  ✗ 无法读取无障碍开关")
                return
            }
            val result = adbClient.executeShellCommand("$settings put secure accessibility_enabled 1").trim()
            if (result.isEmpty()) {
                onAccessibilityApplied()
                markSuccess("  ✓ 成功")
            } else {
                markFailure("  ✗ $result")
            }
        } catch (error: Exception) {
            markFailure("  ✗ ${error.message}")
        }
    }

    private fun rebindExistingService(settings: String, current: String, service: String) {
        val others = current.split(':')
            .filter { it.isNotEmpty() && !isTargetAccessibilityComponent(it, packageName, serviceClass) }
            .joinToString(":")
        if (others.isNotEmpty()) {
            // 保留其他应用的无障碍组件不中断，仅移除再重加本应用组件以触发系统重新绑定。
            val removeResult = adbClient.executeShellCommand(
                "$settings put secure enabled_accessibility_services '$others'",
            ).trim()
            if (removeResult.isNotEmpty()) {
                markFailure("  ✗ $removeResult")
                return
            }
            val restoreResult = adbClient.executeShellCommand(
                "$settings put secure enabled_accessibility_services '$others:$service'",
            ).trim()
            if (restoreResult.isEmpty()) {
                onAccessibilityApplied()
                markSuccess("  ✓ 已重新绑定")
            } else {
                markFailure("  ✗ $restoreResult")
            }
        } else {
            val offResult = adbClient.executeShellCommand("$settings put secure accessibility_enabled 0").trim()
            if (offResult.isNotEmpty()) {
                markFailure("  ✗ $offResult")
                return
            }
            val onResult = adbClient.executeShellCommand("$settings put secure accessibility_enabled 1").trim()
            if (onResult.isEmpty()) {
                onAccessibilityApplied()
                markSuccess("  ✓ 已重新绑定")
            } else {
                markFailure("  ✗ $onResult")
            }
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
