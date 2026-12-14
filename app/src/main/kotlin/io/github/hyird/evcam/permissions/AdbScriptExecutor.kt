package io.github.hyird.evcam.permissions

import java.io.IOException

internal interface AdbScriptConnection : AutoCloseable {
    fun executeShellCommand(command: String): String
    fun requestRoot(): String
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
    fun executeWithRetry(scriptPath: String): Boolean {
        var requestedRoot = false
        repeat(2) { attempt ->
            try {
                if (attempt > 0) {
                    log("[INFO] 首次执行未成功，等待 3 秒后自动重试...")
                    pause(RETRY_DELAY_MS)
                }
                if (!connectAdb()) return@repeat
                val uid = shellUid() ?: return false
                if (uid != 0) {
                    if (requestedRoot) return deny(uid)
                    requestedRoot = true
                    if (!switchToRoot(uid)) return false
                }
                log("[INFO] 已确认 ADB shell UID 为 0，执行 adb remount")
                log("[INFO]   ${adbClient.remount()}")
                val currentUid = shellUid() ?: return false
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

    // Restarting adbd can close the stream before it sends a response. Only
    // the UID observed after a fresh handshake establishes the new identity.
    private fun switchToRoot(uid: Int): Boolean {
        log("[INFO] ADB shell UID 为 $uid，尝试设置 root 属性并重启 adbd")
        val afterRestart = reconnectAfter {
            adbClient.executeShellCommand("setprop service.adb.root 1 && setprop ctl.restart adbd")
        } ?: return false
        if (afterRestart == 0) return true

        log("[INFO] ADB shell UID 仍为 $afterRestart，尝试 adb root 一次")
        val afterRetry = reconnectAfter(adbClient::requestRoot) ?: return false
        return afterRetry == 0 || deny(afterRetry)
    }

    private fun reconnectAfter(request: () -> String): Int? {
        try {
            val message = request().trim()
            if (message.isNotEmpty()) log("[INFO] $message")
        } catch (_: IOException) {
            log("[INFO] ADB 连接已断开，将重新确认 shell 身份")
        } finally {
            adbClient.close()
        }
        for (attempt in 1..RECONNECT_ATTEMPTS) {
            pause(attempt * 1_000L)
            try {
                if (connectAdb()) return shellUid()
            } catch (error: IOException) {
                log("[WARN] 第 ${attempt} 次重连失败，${error.message}")
            }
            adbClient.close()
        }
        log("[ERROR] 无法重新连接 ADB，已停止操作")
        return null
    }

    private fun shellUid(): Int? {
        val output = try {
            adbClient.executeShellCommand("id -u").trim()
        } catch (_: IOException) {
            log("[ERROR] 无法读取 ADB shell 的 UID，已停止操作")
            return null
        }
        val uid = output.toIntOrNull()
        if (uid == null || uid < 0 || uid.toString() != output) {
            log("[ERROR] 无法确认 ADB shell 的 UID，已停止操作")
            return null
        }
        return uid
    }

    private fun deny(uid: Int): Boolean {
        log("[ERROR] 系统白名单需要 ADB shell 具有 root 权限（UID 0），当前 UID 为 $uid，已停止操作")
        return false
    }

    private companion object {
        const val RECONNECT_ATTEMPTS = 3
        const val RETRY_DELAY_MS = 3000L
        const val SCRIPT_TIMEOUT_MS = 60000
    }
}
