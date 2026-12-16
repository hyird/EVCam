package io.github.hyird.evcam.permissions

import io.github.hyird.evcam.update.AppRelease
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch

class AdbApkInstallerTest {
    @get:Rule val dir = TemporaryFolder()
    private val bytes = ByteArray(131073) { (it * 29).toByte() }
    private val digest = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    private val release = AppRelease.parse(
        """{"versionName":"1.0.6","versionCode":7,"size":${bytes.size},"sha256":"$digest"}""",
    )
    private val apk by lazy { dir.newFile("download '1'.apk").apply { writeBytes(bytes) } }

    private fun endpoint(command: String) = URI(Regex("http://[0-9.:]+/[a-f0-9-]+").find(command)!!.value)

    private fun request(uri: URI, path: String = uri.path): ByteArray = Socket().use { socket ->
        socket.connect(InetSocketAddress(uri.host, uri.port), 2_000)
        assertTrue(socket.inetAddress.isLoopbackAddress)
        socket.soTimeout = 2_000
        socket.getOutputStream().write("GET $path HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
        socket.getInputStream().readBytes()
    }

    @Test fun shellReceivesOneCompleteBinaryAndTheOriginalRemainsAvailable() = runBlocking {
        val installer = AdbApkInstaller({ command ->
            val uri = endpoint(command)
            val body = uri.toURL().openStream().use { it.readBytes() }
            assertArrayEquals(bytes, body)
            assertThrows(IOException::class.java) { request(uri) }
            "Success\r\n"
        }, {})
        assertTrue(installer.install(apk, release, userId = 10))
        assertArrayEquals(bytes, apk.readBytes())
    }

    @Test fun noBytesAreServedToAnUnrelatedLocalRequest() = runBlocking {
        val installer = AdbApkInstaller({ command ->
            assertEquals(0, request(endpoint(command), "/other.apk").size)
            "Success"
        }, {})
        assertFalse(installer.install(apk, release, userId = 10))
    }

    @Test fun invalidLengthNeverReachesTheInstaller() = runBlocking {
        apk.writeBytes(bytes.copyOf(10))
        val installer = AdbApkInstaller({ error("Unexpected installation") }, {})
        assertFalse(installer.install(apk, release, userId = 10))
    }

    @Test fun failedShellClosesTheListenerEvenIfNoTransferStarted() = runBlocking {
        lateinit var uri: URI
        val messages = mutableListOf<String>()
        val installer = AdbApkInstaller({ command ->
            uri = endpoint(command)
            "curl: connection refused"
        }, messages::add)
        assertFalse(installer.install(apk, release, userId = 10))
        assertTrue(messages.any { it.contains("connection refused") })
        assertThrows(IOException::class.java) { request(uri) }
        Unit
    }

    @Test fun failedPackageManagerResponseCannotBeMistakenForSuccess() = runBlocking {
        val installer = AdbApkInstaller({ command ->
            assertArrayEquals(bytes, endpoint(command).toURL().openStream().use { it.readBytes() })
            "Failure [INSTALL_FAILED: unsuccessful]"
        }, {})
        assertFalse(installer.install(apk, release, userId = 10))
    }

    @Test fun cancellationClosesAPartialRequestAndStopsTheShell() = runBlocking {
        val connected = CompletableDeferred<Socket>()
        val installer = AdbApkInstaller({ command ->
            val uri = endpoint(command)
            val socket = Socket(uri.host, uri.port)
            socket.soTimeout = 2_000
            socket.getOutputStream().write("GET /".toByteArray())
            connected.complete(socket)
            CountDownLatch(1).await()
            error("Shell unexpectedly resumed")
        }, {})
        val job = launch(Dispatchers.IO) { installer.install(apk, release, userId = 10) }
        withTimeout(5_000) {
            connected.await().use { socket ->
                job.cancelAndJoin()
                assertTrue(job.isCancelled)
                // Closing with unread request bytes can reset TCP instead of returning EOF.
                // A timeout or any response bytes still fail the test.
                try {
                    assertEquals(-1, socket.getInputStream().read())
                } catch (_: SocketException) {
                    assertFalse(socket.isClosed)
                }
            }
        }
    }
}
