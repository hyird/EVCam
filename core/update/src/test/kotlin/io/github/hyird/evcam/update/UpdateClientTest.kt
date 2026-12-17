package io.github.hyird.evcam.update

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

class UpdateClientTest {
    @get:Rule val dir = TemporaryFolder()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val base = URL("http://127.0.0.1:${server.address.port}/update/")
    private val client = UpdateClient(Job(), base)
    private val content = ByteArray(65536) { (it * 31).toByte() }
    private val digest = MessageDigest.getInstance("SHA-256").digest(content).toHexString()
    private val metadata = """{"versionName":"1.0.1","versionCode":2,"size":${content.size},"sha256":"$digest"}"""
    private val release = AppRelease.parse(metadata)
    private val partial get() = File(dir.root, "$digest.part")
    private val apk get() = File(dir.root, release.assetName)

    @After fun stop() = server.stop(0)

    private fun HttpExchange.respond(status: Int, bytes: ByteArray, range: String? = null) {
        if (range != null) responseHeaders.add("Content-Range", range)
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private fun serveApk(handler: (HttpExchange) -> Unit) {
        server.createContext("/update/evcam-1.0.1.apk", handler)
        server.start()
    }

    @Test fun versionCodeAloneDecidesWhetherToOfferAnUpdate() {
        server.createContext("/update/latest.json") { it.respond(200, metadata.toByteArray()) }
        server.start()
        assertEquals("1.0.1", client.latestAfter(1)?.versionName)
        assertNull(client.latestAfter(2))
        assertNull(client.latestAfter(3))
    }

    @Test fun cancelledDownloadResumesFromDiskAndChecksTheWholeFile() {
        val requested = AtomicReference<String>()
        serveApk { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            if (range == null) exchange.respond(200, content) else {
                requested.set(range)
                val start = range.removePrefix("bytes=").removeSuffix("-").toInt()
                exchange.respond(206, content.copyOfRange(start, content.size), "bytes $start-65535/65536")
            }
        }
        val job = Job()
        assertThrows(CancellationException::class.java) {
            UpdateClient(job, base).download(release, dir.root) { if (it > 0) job.cancel() }
        }
        val offset = partial.length()
        assertTrue(offset in 1L until release.size)
        assertFalse(apk.exists())
        val progress = mutableListOf<Int>()
        val complete = client.download(release, dir.root) { progress.add(it) }
        assertEquals("bytes=$offset-", requested.get())
        assertEquals((offset * 100 / release.size).toInt(), progress.first())
        assertTrue(progress.zipWithNext().all { (a, b) -> b > a })
        assertEquals(100, progress.last())
        assertArrayEquals(content, complete.readBytes())
        assertFalse(partial.exists())
        complete.writeBytes(content.reversedArray())
        assertFalse(client.matches(complete, release))
    }

    @Test fun fullResponseToRangeReplacesTheOldPrefix() {
        partial.writeBytes(byteArrayOf(1, 2, 3))
        serveApk { it.respond(200, content) }
        assertArrayEquals(content, client.download(release, dir.root) {}.readBytes())
    }

    @Test fun rejectedRangeRetriesWithoutAnOffset() {
        partial.writeBytes(byteArrayOf(1, 2, 3))
        serveApk {
            if (it.requestHeaders.containsKey("Range")) it.respond(416, byteArrayOf(0)) else it.respond(200, content)
        }
        assertArrayEquals(content, client.download(release, dir.root) {}.readBytes())
    }

    @Test fun wrongContentRangeCannotCorruptAnExistingPrefix() {
        val prefix = content.copyOf(11)
        partial.writeBytes(prefix)
        serveApk { it.respond(206, content.copyOfRange(11, content.size), "bytes 10-65534/65536") }
        assertThrows(IOException::class.java) { client.download(release, dir.root) {} }
        assertArrayEquals(prefix, partial.readBytes())
        assertFalse(apk.exists())
    }

    @Test fun shortResponseCannotBePublished() {
        serveApk { it.respond(200, content.copyOf(20)) }
        assertThrows(IOException::class.java) { client.download(release, dir.root) {} }
        assertFalse(apk.exists())
    }

    @Test fun invalidDigestIsDiscardedAndNeverReachesOneHundredPercent() {
        val progress = mutableListOf<Int>()
        serveApk { it.respond(200, content.reversedArray()) }
        assertThrows(UpdateClient.InvalidDigest::class.java) {
            client.download(release, dir.root) { progress.add(it) }
        }
        assertFalse(100 in progress)
        assertFalse(apk.exists())
        assertFalse(partial.exists())
    }
}
