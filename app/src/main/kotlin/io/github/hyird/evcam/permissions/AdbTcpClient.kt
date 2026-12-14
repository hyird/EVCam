package io.github.hyird.evcam.permissions

import android.util.Log
import io.github.hyird.evcam.permissions.AdbProtocol.ADB_AUTH_RSAPUBLICKEY
import io.github.hyird.evcam.permissions.AdbProtocol.A_AUTH
import io.github.hyird.evcam.permissions.AdbProtocol.A_CLSE
import io.github.hyird.evcam.permissions.AdbProtocol.A_OKAY
import io.github.hyird.evcam.permissions.AdbProtocol.A_OPEN
import io.github.hyird.evcam.permissions.AdbProtocol.A_WRTE
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

internal class AdbTcpClient(
    private val keyStore: AdbKeyStore,
    private val isCancelled: () -> Boolean,
) : AdbScriptConnection {
    @Volatile private var socket: Socket? = null
    private var socketIn: InputStream? = null
    private var socketOut: OutputStream? = null
    private var localIdCounter = 1

    val isConnected: Boolean
        get() = socket?.isClosed == false

    fun resetSession() {
        localIdCounter = 1
        close()
    }

    fun resetConnection(log: (String) -> Unit) {
        close()
        AdbTcpConnectionHelper.resetLocalConnection(log)
    }

    fun connectWithCandidates(log: (String) -> Unit): Boolean {
        val hosts = AdbTcpConnectionHelper.discoverCandidateHosts()
        log("尝试连接 ADB (端口 $ADB_PORT)...")
        var lastException: IOException? = null
        for (host in hosts) {
            if (isCancelled()) break
            try {
                log("  → $host:$ADB_PORT ...")
                connect(host = host, connectTimeoutMs = ADB_CONNECT_TIMEOUT_MS, readTimeoutMs = ADB_READ_TIMEOUT_MS)
                log("  ✓ 已连接 $host:$ADB_PORT")
                return true
            } catch (e: IOException) {
                val reason = e.message ?: e::class.java.simpleName
                log("  ✗ $host - $reason")
                lastException = e
            }
        }

        log("")
        log("✗ 无法连接到 ADB (所有地址均失败)")
        log("")
        log("请确认：")
        log("  1. 开发者选项中已开启 USB 调试")
        log("  2. 通过 PC 执行: adb tcpip 5555")
        log("  3. 设备已连接 WiFi（部分设备需要）")
        if (lastException != null) Log.e(TAG, "ADB connect failed (all hosts)", lastException)
        return false
    }

    fun connectLocalForPatrol(): AdbHandshake {
        resetSession()
        connect(ADB_HOST, ADB_CONNECT_TIMEOUT_MS, ADB_READ_TIMEOUT_MS)
        return AdbProtocol.handshake(requireNotNull(socketIn), requireNotNull(socketOut)) { token ->
            if (keyStore.loadExisting()) keyStore.signToken(token) else null
        }
    }

    fun performHandshake(log: (String) -> Unit): Boolean {
        val result = AdbProtocol.handshake(requireNotNull(socketIn), requireNotNull(socketOut)) { token ->
            log("ADB 需要认证...")
            keyStore.loadOrGenerate()
            keyStore.signToken(token)
        }
        when (result) {
            AdbHandshake.DIRECT -> {
                log("✓ ADB 已直连，无需密钥认证")
                return true
            }
            AdbHandshake.AUTHENTICATED -> {
                log("✓ 认证成功（已知密钥）")
                return true
            }
            AdbHandshake.UNEXPECTED -> {
                log("✗ ADB 握手响应异常")
                return false
            }
            AdbHandshake.AUTH_REQUIRED -> Unit
        }

        // 只有从前台发起的连接才会提交新公钥并等待用户确认。
        log("发送公钥，请在设备上确认 USB 调试授权...")
        sendMessage(A_AUTH, ADB_AUTH_RSAPUBLICKEY, 0, keyStore.adbPublicKeyBytes())
        val previousTimeout = socket?.soTimeout ?: ADB_READ_TIMEOUT_MS
        setReadTimeout(ADB_AUTH_ACCEPT_TIMEOUT_MS)
        val reply = try {
            readMessage()
        } finally {
            setReadTimeout(previousTimeout)
        }
        if (reply.command == AdbProtocol.A_CNXN) {
            log("✓ 认证成功（用户已授权）")
            return true
        }
        log("✗ 认证失败，请在设备上允许 USB 调试，或检查 ADB 安全设置")
        return false
    }

    override fun executeShellCommand(command: String): String = executeStream("shell:$command")

    override fun requestRoot(): String = executeStream("root:").trim()

    override fun remount(): String = executeStream("remount:").trim()

    override fun executeShellCommandStreaming(command: String, log: (String) -> Unit): Boolean {
        val lineBuffer = StringBuilder()
        var hasError = false
        executeStream("shell:$command") { chunk ->
            lineBuffer.append(chunk)
            var index = lineBuffer.indexOf("\n")
            while (index >= 0) {
                val line = lineBuffer.substring(0, index)
                lineBuffer.delete(0, index + 1)
                log(line)
                if (line.contains("[ERROR]")) hasError = true
                index = lineBuffer.indexOf("\n")
            }
        }
        if (lineBuffer.isNotEmpty()) {
            val remaining = lineBuffer.toString()
            log(remaining)
            if (remaining.contains("[ERROR]")) hasError = true
        }
        return !hasError
    }

    override fun setReadTimeout(timeoutMs: Int) {
        socket?.soTimeout = timeoutMs
    }

    override fun close() {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        socketIn = null
        socketOut = null
    }

    private fun executeStream(serviceName: String): String {
        val output = StringBuilder()
        executeStream(serviceName) { output.append(it) }
        return output.toString()
    }

    private fun executeStream(serviceName: String, onChunk: (String) -> Unit) {
        if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException()
        val localId = localIdCounter++
        sendMessage(A_OPEN, localId, 0, (serviceName + "\u0000").toByteArray(Charsets.UTF_8))
        var streamOpen = true
        while (streamOpen) {
            val message = readMessage()
            when (message.command) {
                A_OKAY -> Unit
                A_WRTE -> {
                    sendMessage(A_OKAY, localId, message.arg0, null)
                    message.data?.let { onChunk(String(it, Charsets.UTF_8)) }
                }
                A_CLSE -> {
                    sendMessage(A_CLSE, localId, message.arg0, null)
                    streamOpen = false
                }
                else -> streamOpen = false
            }
        }
    }

    private fun connect(host: String, connectTimeoutMs: Int, readTimeoutMs: Int) {
        close()
        val connection = Socket()
        socket = connection
        try {
            connection.connect(InetSocketAddress(host, ADB_PORT), connectTimeoutMs)
            connection.soTimeout = readTimeoutMs
            socketIn = connection.getInputStream()
            socketOut = connection.getOutputStream()
        } catch (error: IOException) {
            close()
            throw error
        }
    }

    private fun sendMessage(command: Int, arg0: Int, arg1: Int, data: ByteArray?) {
        AdbProtocol.write(requireNotNull(socketOut), command, arg0, arg1, data)
    }

    private fun readMessage(): AdbMessage {
        return AdbProtocol.read(requireNotNull(socketIn))
    }

    companion object {
        private const val TAG = "AdbTcpClient"
        const val INSTALL_TIMEOUT_MS = 120000
    }
}
