package io.github.hyird.evcam.update

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.*
import java.util.concurrent.atomic.AtomicReference

private const val TRANSFER_HOST = "127.0.0.1"

class AdbApkInstaller(
    private val shell: (String) -> String,
    private val log: (String) -> Unit,
) {
    suspend fun install(apk: File, release: AppRelease, userId: Int): Boolean {
        require(userId >= 0)
        if (!apk.isFile || apk.length() != release.size) {
            log("✗ 安装包已变更，请重新下载")
            return false
        }
        log("正在通过本机 ADB 传输并校验安装包…")
        val ticket = UUID.randomUUID().toString()
        return ServerSocket(0, 1, InetAddress.getByName(TRANSFER_HOST)).use { server ->
            val url = "http://$TRANSFER_HOST:${server.localPort}/$ticket"
            coroutineScope {
                val transfer = async(Dispatchers.IO) { sendApk(server, ticket, apk, release.size) }
                try {
                    val reply = runInterruptible { shell(installCommand(url, release, userId)) }.trim()
                    if (reply == "Success" && transfer.await()) {
                        log("✓ 安装成功")
                        true
                    } else {
                        log("✗ 安装失败，${reply.ifEmpty { "安装器未返回结果" }}")
                        false
                    }
                } finally {
                    transfer.cancel()
                }
            }
        }
    }

    private suspend fun sendApk(server: ServerSocket, ticket: String, apk: File, size: Long): Boolean =
        withTimeoutOrNull(35_000L) {
            suspendCancellableCoroutine { transfer ->
                // Cancellation can race accept(). Close the socket doing the blocking I/O,
                // and check again after handing ownership from the listener to the peer.
                val active = AtomicReference<Closeable>(server)
                transfer.invokeOnCancellation {
                    try {
                        active.get().close()
                    } catch (_: IOException) {
                        // The peer may already have closed during cancellation.
                    }
                }
                transfer.resumeWith(runCatching {
                    server.accept().use { client ->
                        active.set(client)
                        server.close()
                        transfer.isActive && serveOnce(client, ticket, apk, size)
                    }
                })
            }
        } ?: throw SocketTimeoutException("APK 传输超时")

    // Only accept one local GET for this update. The download path stays inside the app.
    private fun serveOnce(client: Socket, ticket: String, apk: File, size: Long): Boolean {
        val input = client.getInputStream().buffered()
        val headers = StringBuilder()
        while (!headers.endsWith("\r\n\r\n")) {
            val byte = input.read()
            if (byte < 0 || headers.length >= 4096) return false
            headers.append(byte.toChar())
        }
        if (!headers.startsWith("GET /$ticket HTTP/1.1\r\n")) return false
        val output = client.getOutputStream()
        output.write("HTTP/1.1 200 OK\r\nContent-Length: $size\r\nConnection: close\r\n\r\n".toByteArray())
        return apk.inputStream().use { it.copyTo(output) == size }
    }

    // Open the verified file as stdin, then unlink it before pm can replace this process.
    // Keep the initiating user even if the foreground user changes during the transfer.
    private fun installCommand(url: String, release: AppRelease, userId: Int): String = $$"""
        set -e
        command -v curl >/dev/null || { echo '车机缺少 curl，请选择手动安装'; exit 1; }
        apk=$(mktemp /data/local/tmp/evcam-update.XXXXXXXX)
        trap 'rm -f "$apk"' EXIT
        trap 'exit 1' HUP INT TERM
        curl -q -fsS --noproxy '*' --http1.1 --connect-timeout 5 --max-time 30 -o "$apk" '$$url'
        [ "$(stat -c %s "$apk")" = "$${release.size}" ] || { echo '安装包大小不匹配'; exit 1; }
        digest=$(sha256sum "$apk")
        [ "${digest%% *}" = "$${release.sha256}" ] || { echo '安装包 SHA-256 不匹配'; exit 1; }
        {
            rm -f "$apk"
            trap - EXIT
            pm install -r --user $$userId -S $${release.size}
        } < "$apk"
    """.trimIndent()
}
