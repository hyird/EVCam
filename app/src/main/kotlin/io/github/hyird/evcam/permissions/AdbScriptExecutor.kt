package io.github.hyird.evcam.permissions

internal interface AdbScriptConnection : AdbShellConnection {
    fun remount(): String
    fun setReadTimeout(timeoutMs: Int)
    fun executeShellCommandStreaming(command: String, log: (String) -> Unit): Boolean
}

internal class AdbScriptExecutor(
    private val adbClient: AdbScriptConnection,
    private val connectAdb: () -> Boolean,
    private val log: (String) -> Unit,
    private val pause: (Long) -> Unit = Thread::sleep,
) {
    private val identity = AdbShellIdentity(adbClient, connectAdb, log, pause)

    fun executeWithRetry(scriptPath: String): Boolean {
        var requestedRoot = false
        repeat(2) { attempt ->
            try {
                if (attempt > 0) {
                    log("[INFO] 首次执行未成功，等待 3 秒后自动重试...")
                    pause(RETRY_DELAY_MS)
                }
                if (!connectAdb()) return@repeat
                val uid = identity.shellUid() ?: return false
                if (uid != 0) {
                    if (requestedRoot) return deny(uid)
                    requestedRoot = true
                    if (!switchToRoot(uid)) return false
                }
                log("[INFO] 已确认 ADB shell UID 为 0，执行 adb remount")
                log("[INFO]   ${adbClient.remount()}")
                val currentUid = identity.shellUid() ?: return false
                if (currentUid != 0) return deny(currentUid)
                adbClient.setReadTimeout(SCRIPT_TIMEOUT_MS)
                if (adbClient.executeShellCommandStreaming("sh $scriptPath", log)) {
                    log("✓ 脚本执行成功")
                    return true
                }
                log("✗ 脚本执行过程中出现错误，请检查日志")
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            } catch (error: Exception) {
                log("[ERROR] ADB 操作失败，${error.message}")
            } finally {
                adbClient.close()
            }
        }
        return false
    }

    private fun switchToRoot(uid: Int): Boolean {
        log("[INFO] ADB shell UID 为 $uid，尝试设置 root 属性并重启 adbd")
        val afterRestart = identity.reconnectAfter {
            adbClient.executeShellCommand("setprop service.adb.root 1 && setprop ctl.restart adbd")
        } ?: return false
        if (afterRestart == 0) return true

        log("[INFO] ADB shell UID 仍为 $afterRestart，尝试 adb root 一次")
        val afterRetry = identity.reconnectAfter(adbClient::requestRoot) ?: return false
        return afterRetry == 0 || deny(afterRetry)
    }

    private fun deny(uid: Int): Boolean {
        log("[ERROR] 系统白名单需要 ADB shell 具有 root 权限（UID 0），当前 UID 为 $uid，已停止操作")
        return false
    }

    private companion object {
        const val RETRY_DELAY_MS = 3000L
        const val SCRIPT_TIMEOUT_MS = 60000
    }
}
