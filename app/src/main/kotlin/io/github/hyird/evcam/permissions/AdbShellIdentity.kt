package io.github.hyird.evcam.permissions

import java.io.IOException

internal interface AdbShellConnection : AutoCloseable {
    fun executeShellCommand(command: String): String
    fun requestRoot(): String
}

internal class AdbShellIdentity(
    private val adbClient: AdbShellConnection,
    private val connectAdb: () -> Boolean,
    private val log: (String) -> Unit,
    private val pause: (Long) -> Unit = Thread::sleep,
) {
    // A restart can drop the stream before its reply. Trust only the UID on the new connection.
    fun reconnectAfter(request: () -> String): Int? {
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

    fun shellUid(): Int? {
        val output = try {
            adbClient.executeShellCommand("id -u").trim()
        } catch (_: IOException) {
            log("[ERROR] 无法读取 ADB shell 的 UID，已停止操作")
            return null
        }
        val uid = output.toIntOrNull()
        if (uid == null || uid < 0 || uid.toString() != output) {
            val preview = output.replace("\r", "\\r").replace("\n", "\\n").take(64).ifEmpty { "<empty>" }
            log("[ERROR] 无法确认 ADB shell 的 UID（输出: $preview），已停止操作")
            return null
        }
        return uid
    }

    private companion object {
        const val RECONNECT_ATTEMPTS = 3
    }
}
