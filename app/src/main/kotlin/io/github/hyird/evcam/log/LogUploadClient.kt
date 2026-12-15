package io.github.hyird.evcam.log

import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPOutputStream

internal class LogUploadClient(
    private val job: Job,
    private val endpoint: URL = URL(DEFAULT_ENDPOINT),
    private val maxCompressedBytes: Int = MAX_COMPRESSED_BYTES,
) {
    data class Metadata(
        val versionName: String,
        val versionCode: Long,
        val vehicleModel: String,
        val device: String,
    )

    data class UploadResult(
        val id: String,
        val compressedBytes: Int,
        val lineCount: Int,
    )

    @Volatile private var connection: HttpURLConnection? = null

    fun disconnect() {
        connection?.disconnect()
    }

    fun upload(lines: List<String>, metadata: Metadata): UploadResult {
        if (lines.isEmpty()) throw IOException("日志为空")
        job.ensureActive()
        val (payload, includedLines) = compressBounded(lines, metadata)
        job.ensureActive()
        val http = endpoint.openConnection() as HttpURLConnection
        connection = http
        try {
            http.requestMethod = "POST"
            http.connectTimeout = CONNECT_TIMEOUT_MS
            http.readTimeout = READ_TIMEOUT_MS
            http.doOutput = true
            http.useCaches = false
            http.setFixedLengthStreamingMode(payload.size)
            http.setRequestProperty("Content-Type", "application/gzip")
            http.setRequestProperty("Accept", "application/json")
            http.setRequestProperty("X-EVCam-Version", sanitizeHeader("${metadata.versionName}+${metadata.versionCode}"))
            http.setRequestProperty("X-EVCam-Model", sanitizeHeader(metadata.vehicleModel))
            http.setRequestProperty("X-EVCam-Device", sanitizeHeader(metadata.device))
            http.outputStream.use { out ->
                out.write(payload)
                out.flush()
            }
            job.ensureActive()
            val status = http.responseCode
            val body = readBody(http)
            if (status !in 200..299) {
                throw when (status) {
                    413 -> IOException("日志体积超过服务器限制")
                    429 -> IOException("上传过于频繁，请稍后重试")
                    else -> IOException("服务器返回 HTTP $status")
                }
            }
            val id = parseId(body)
            return UploadResult(id = id, compressedBytes = payload.size, lineCount = includedLines)
        } finally {
            connection = null
            http.disconnect()
        }
    }

    private fun compressBounded(lines: List<String>, metadata: Metadata): Pair<ByteArray, Int> {
        val header = buildHeader(metadata)
        var start = 0
        var payload = gzip(header, lines, start)
        while (payload.size > maxCompressedBytes && start < lines.size) {
            // Keep the newest tail where recent faults and metrics live.
            val remaining = lines.size - start
            val drop = (remaining / 3).coerceAtLeast(1)
            start = (start + drop).coerceAtMost(lines.size)
            payload = gzip(header, lines, start)
        }
        if (payload.size > maxCompressedBytes) {
            throw IOException("日志压缩后仍超过上限 (${payload.size} B)")
        }
        return payload to (lines.size - start)
    }

    private fun buildHeader(metadata: Metadata): List<String> = listOf(
        "=== EVCam Diagnostic Log ===",
        "version=${metadata.versionName} (${metadata.versionCode})",
        "model=${metadata.vehicleModel}",
        "device=${metadata.device}",
        "",
    )

    private fun gzip(header: List<String>, lines: List<String>, startIndex: Int): ByteArray {
        val raw = ByteArrayOutputStream(16 * 1024)
        GZIPOutputStream(raw).use { gz ->
            OutputStreamWriter(gz, Charsets.UTF_8).use { writer ->
                for (line in header) {
                    writer.write(line)
                    writer.write('\n'.code)
                }
                if (startIndex > 0) {
                    writer.write("... truncated earliest $startIndex line(s) to fit upload limit ...\n")
                }
                for (i in startIndex until lines.size) {
                    writer.write(lines[i])
                    writer.write('\n'.code)
                }
            }
        }
        return raw.toByteArray()
    }

    private fun readBody(http: HttpURLConnection): String {
        val stream = runCatching {
            if (http.responseCode in 200..299) http.inputStream else http.errorStream
        }.getOrNull() ?: return ""
        return stream.bufferedReader(Charsets.UTF_8).use { reader ->
            val buf = CharArray(MAX_RESPONSE_CHARS)
            val count = reader.read(buf)
            if (count <= 0) "" else String(buf, 0, count).trim()
        }
    }

    private fun parseId(body: String): String {
        if (body.isBlank()) return ""
        return runCatching { JSONObject(body).optString("id", "").trim() }
            .getOrElse { body.take(64) }
    }

    private fun sanitizeHeader(value: String): String = buildString(value.length.coerceAtMost(MAX_HEADER_LEN)) {
        for (ch in value) {
            if (length >= MAX_HEADER_LEN) break
            if (ch.code in 0x20..0x7E) append(ch)
        }
    }.trim().ifEmpty { "unknown" }

    companion object {
        const val DEFAULT_ENDPOINT = "https://evcam.a-z.xin/logs/upload"
        const val MAX_COMPRESSED_BYTES = 4 * 1024 * 1024
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 20_000
        private const val MAX_RESPONSE_CHARS = 4_096
        private const val MAX_HEADER_LEN = 128
    }
}
