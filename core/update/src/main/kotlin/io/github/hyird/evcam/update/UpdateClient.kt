package io.github.hyird.evcam.update

import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest

internal class UpdateClient(
    private val job: Job,
    private val base: URL = URL("https://evcam.a-z.xin/update/"),
) {
    class InvalidDigest : IOException()

    @Volatile private var connection: HttpURLConnection? = null

    fun disconnect() {
        connection?.disconnect()
    }

    fun latestAfter(installedCode: Long): AppRelease? = get("latest.json") { response ->
        if (response.responseCode != HttpURLConnection.HTTP_OK) throw IOException("Update metadata unavailable")
        val text = response.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        AppRelease.parse(text).takeIf { it.versionCode > installedCode }
    }

    fun download(release: AppRelease, dir: File, onProgress: (Int) -> Unit): File {
        val apk = File(dir, release.assetName)
        if (matches(apk, release)) {
            onProgress(100)
            return apk
        }
        // Only completed files get an .apk name. A different digest cannot reuse an old prefix.
        val partial = File(dir, "${release.sha256}.part")
        var offset = partial.length()
        if (offset > release.size) {
            Files.delete(partial.toPath())
            offset = 0
        }
        if (offset < release.size) {
            val complete = get(release.assetName, offset) { response ->
                if (offset > 0 && response.responseCode == 416) return@get false
                receive(response, partial, release.size, offset, onProgress)
                true
            }
            if (!complete) {
                get(release.assetName) { receive(it, partial, release.size, 0, onProgress) }
            }
        }
        if (!matches(partial, release)) {
            Files.deleteIfExists(partial.toPath())
            throw InvalidDigest()
        }
        job.ensureActive()
        Files.move(partial.toPath(), apk.toPath(), ATOMIC_MOVE)
        onProgress(100)
        return apk
    }

    private fun receive(
        response: HttpURLConnection,
        partial: File,
        size: Long,
        offset: Long,
        onProgress: (Int) -> Unit,
    ) {
        val start = when (response.responseCode) {
            HttpURLConnection.HTTP_OK -> 0L // Server ignored Range: truncate instead of appending.
            HttpURLConnection.HTTP_PARTIAL -> {
                val range = response.getHeaderField("Content-Range")
                if (offset == 0L || range != "bytes $offset-${size - 1}/$size") throw IOException("Invalid range")
                offset
            }
            else -> throw IOException("APK unavailable")
        }
        val length = response.contentLengthLong
        if (length >= 0 && length != size - start) throw IOException("Unexpected APK length")
        var downloaded = start
        var progress = -1
        fun report() {
            val percent = (downloaded.toDouble() / size * 100).toInt().coerceAtMost(99)
            if (percent != progress) {
                progress = percent
                onProgress(percent)
            }
        }
        if (start > 0 && partial.length() != start) throw IOException("Partial file changed")
        report()
        response.inputStream.use { input ->
            FileOutputStream(partial, start > 0).use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    job.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > size - downloaded) throw IOException("APK exceeds declared size")
                    output.write(buffer, 0, count)
                    downloaded += count
                    report()
                }
            }
        }
        if (downloaded != size) throw IOException("Incomplete APK")
    }

    fun matches(file: File, release: AppRelease): Boolean {
        if (file.length() != release.size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                job.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().toHexString() == release.sha256
    }

    private inline fun <T> get(name: String, offset: Long = 0, read: (HttpURLConnection) -> T): T {
        val request = URL(base, name).openConnection() as HttpURLConnection
        request.instanceFollowRedirects = false
        request.useCaches = false
        request.connectTimeout = 15_000
        request.readTimeout = 30_000
        request.setRequestProperty("User-Agent", "EVCam-Android")
        request.setRequestProperty("Accept-Encoding", "identity")
        if (offset > 0) request.setRequestProperty("Range", "bytes=$offset-")
        connection = request
        return try {
            job.ensureActive()
            read(request)
        } finally {
            connection = null
            request.disconnect()
        }
    }
}
