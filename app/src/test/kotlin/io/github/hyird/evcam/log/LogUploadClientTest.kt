package io.github.hyird.evcam.log

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URL
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream

class LogUploadClientTest {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val endpoint = URL("http://127.0.0.1:${server.address.port}/logs/upload")
    private val metadata = LogUploadClient.Metadata(
        versionName = "1.0.0",
        versionCode = 1,
        vehicleModel = "galaxy_e5",
        device = "Geely\r\nCar (SDK 30)",
    )

    @After fun stop() = server.stop(0)

    private fun HttpExchange.respond(status: Int, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    @Test fun uploadsGzippedLogWithHeaderMetadataAndParsesServerId() {
        val receivedBody = AtomicReference<ByteArray>()
        val contentType = AtomicReference<String>()
        val deviceHeader = AtomicReference<String>()
        val versionHeader = AtomicReference<String>()
        server.createContext("/logs/upload") { exchange ->
            contentType.set(exchange.requestHeaders.getFirst("Content-Type"))
            deviceHeader.set(exchange.requestHeaders.getFirst("X-EVCam-Device"))
            versionHeader.set(exchange.requestHeaders.getFirst("X-EVCam-Version"))
            receivedBody.set(exchange.requestBody.readBytes())
            exchange.respond(201, """{"id":"20261215_120000_abcdef"}""")
        }
        server.start()

        val result = LogUploadClient(Job(), endpoint).upload(
            listOf("2026-12-15 12:00:00.000 I/CameraEngine: started", "2026-12-15 12:00:01.000 W/EVCamMedia: slow swap"),
            metadata,
        )

        assertEquals("20261215_120000_abcdef", result.id)
        assertEquals(2, result.lineCount)
        assertEquals("application/gzip", contentType.get())
        assertEquals("1.0.0+1", versionHeader.get())
        assertEquals("GeelyCar (SDK 30)", deviceHeader.get())

        val decompressed = GZIPInputStream(ByteArrayInputStream(receivedBody.get())).bufferedReader(Charsets.UTF_8).readText()
        assertTrue(decompressed.contains("version=1.0.0 (1)"))
        assertTrue(decompressed.contains("model=galaxy_e5"))
        assertTrue(decompressed.contains("I/CameraEngine: started"))
        assertTrue(decompressed.contains("W/EVCamMedia: slow swap"))
    }

    @Test fun trimsEarliestLinesToStayUnderCompressedLimit() {
        val receivedBody = AtomicReference<ByteArray>()
        server.createContext("/logs/upload") { exchange ->
            receivedBody.set(exchange.requestBody.readBytes())
            exchange.respond(201, """{"id":"trimmed"}""")
        }
        server.start()

        val lines = (0 until 400).map { i ->
            "line-$i-" + ((i * 7919) % 100000).toString(36) + "-" + (i * 104729).toString(16) + "-" +
                ((i * 15485863L) xor 0x5A5A5A5AL).toString(36)
        }
        val limit = 1500
        val result = LogUploadClient(Job(), endpoint, maxCompressedBytes = limit).upload(lines, metadata)

        assertTrue(result.compressedBytes <= limit)
        assertTrue(result.lineCount in 1 until lines.size)
        val text = GZIPInputStream(ByteArrayInputStream(receivedBody.get())).bufferedReader(Charsets.UTF_8).readText()
        assertTrue(text.contains("truncated earliest"))
        assertTrue(text.contains(lines.last()))
        assertFalse(text.contains(lines.first()))
    }

    @Test fun rejectsRateLimitAndServerErrors() {
        server.createContext("/logs/upload") { it.respond(429, """{"error":"rate limit"}""") }
        server.start()

        val error = assertThrows(IOException::class.java) {
            LogUploadClient(Job(), endpoint).upload(listOf("log line"), metadata)
        }
        assertTrue(error.message?.contains("频繁") == true)
    }

    @Test fun cancelledJobAbortsBeforeNetworkCall() {
        val job = Job().apply { cancel() }
        assertThrows(CancellationException::class.java) {
            LogUploadClient(job, endpoint).upload(listOf("log line"), metadata)
        }
    }
}
