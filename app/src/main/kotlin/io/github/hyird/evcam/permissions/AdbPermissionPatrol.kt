package io.github.hyird.evcam.permissions

/** 本机回环 ADB（密钥认证或车机免密直连）在核验前台用户与进程 UID 匹配后可恢复缺失权限。 */
internal class AdbPermissionPatrol(
    private val client: AdbShellConnection,
    private val connect: () -> AdbHandshake,
    private val packageName: String,
    private val appUid: Int,
    private val sdk: Int,
    private val missing: () -> Set<AppPermission>,
    private val grant: (AdbPermissionCommand) -> Unit,
    private val special: AdbSpecialPermissionGrantHandler,
    private val log: (String) -> Unit,
    pause: (Long) -> Unit = Thread::sleep,
) {
    private val identity = AdbShellIdentity(client, { openSession() != null }, log, pause)

    private fun openSession(): AdbHandshake? = when (val result = connect()) {
        AdbHandshake.DIRECT, AdbHandshake.AUTHENTICATED -> result
        AdbHandshake.AUTH_REQUIRED -> {
            log("本机 ADB 要求密钥认证，已有密钥不可用或未获认可")
            null
        }
        AdbHandshake.UNEXPECTED -> {
            log("本机 ADB 握手响应异常")
            null
        }
    }

    fun check(needed: Set<AppPermission> = missing()): Boolean = client.use {
        if (needed.isEmpty()) return true
        val session = openSession() ?: return false
        val uid = identity.shellUid() ?: return false
        val user = currentAppUser() ?: return false
        if (uid != 0 && uid != 2000) return false
        val pending = missing()
        if (pending.isEmpty()) return true
        val mode = if (session == AdbHandshake.DIRECT) "已直连" else "密钥认证"
        log("Android 用户 $user 缺少权限 $pending (本机 ADB $mode, UID=$uid)")
        AdbPermissionGrantPlan.build(packageName, sdk, user, pending).forEach(grant)
        if (AppPermission.BATTERY in pending) special.handleBatteryWhitelist()
        if (AppPermission.ACCESSIBILITY in pending) special.handleAccessibilityService(user, forceRebind = true)
        val remaining = missing()
        if (remaining.isEmpty()) {
            log("ADB shell UID=$uid，已自动恢复 $pending")
            true
        } else {
            log("ADB shell UID=$uid，未授予 $remaining")
            false
        }
    }

    fun checkRoot(onRootVerified: (AdbShellConnection) -> Unit = {}): Boolean = client.use {
        val session = openSession() ?: return false
        val user = currentAppUser() ?: return false
        val uid = identity.shellUid() ?: return false
        val isRoot = if (session == AdbHandshake.DIRECT) {
            log("本机 ADB 已直连，无需密钥认证，shell UID=$uid")
            uid == 0
        } else {
            when (uid) {
                0 -> true
                2000 -> {
                    log("ADB shell UID 为 2000，向固件请求一次 adb root")
                    val next = identity.reconnectAfter(client::requestRoot)
                    next == 0 && currentAppUser() == user
                }
                else -> false
            }
        }
        if (isRoot) onRootVerified(client)
        isRoot
    }

    // 车机可能同时保留多个 Android 用户。只处理与本进程 UID 匹配的前台用户。
    private fun currentAppUser(): Int? {
        val fast = client.executeShellCommand("cmd activity get-current-user").trim().toIntOrNull()
        val user = (fast ?: client.executeShellCommand("am get-current-user").trim().toIntOrNull())
            ?.takeIf { it >= 0 } ?: return null
        val packages = client.executeShellCommand("cmd package list packages -U --user $user $packageName")
        if (packages.lineSequence().none { it.trim() == "package:$packageName uid:$appUid" }) {
            log("当前 Android 用户与应用进程不匹配，跳过巡检")
            return null
        }
        return user
    }
}
