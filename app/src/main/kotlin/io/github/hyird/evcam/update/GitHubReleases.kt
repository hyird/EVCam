package io.github.hyird.evcam.update

import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal data class AppRelease(val version: ReleaseVersion, val notes: String, val size: Long)

internal class GitHubReleases(private val job: Job) {
    @Volatile private var connection: HttpsURLConnection? = null

    fun disconnect() {
        connection?.disconnect()
    }

    fun latestAfter(installed: ReleaseVersion): AppRelease? {
        var latest: AppRelease? = null
        var page = 1
        do {
            val url = if (page == 1) RELEASES else "$RELEASES?page=$page"
            val more = get(url) { response ->
                val releases = response.inputStream.bufferedReader().use { JSONArray(it.readText()) }
                for (i in 0 until releases.length()) {
                    val entry = releases.optJSONObject(i) ?: continue
                    if (entry.optBoolean("draft", true) || entry.optBoolean("prerelease", true)) continue
                    val version = ReleaseVersion.fromTag(entry.optString("tag_name")) ?: continue
                    if (version <= (latest?.version ?: installed)) continue
                    val size = assetSize(entry, version) ?: continue
                    val notes = if (entry.isNull("body")) "" else entry.optString("body")
                    latest = AppRelease(version, notes, size)
                }
                response.getHeaderField("Link")?.contains("rel=\"next\"") == true
            }
            page++
        } while (more)
        return latest
    }

    private fun assetSize(entry: JSONObject, version: ReleaseVersion): Long? {
        val assets = entry.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            if (asset.optString("state") == "uploaded" &&
                asset.optString("name") == version.assetName &&
                asset.optString("browser_download_url") == version.downloadUrl
            ) {
                return asset.optLong("size").takeIf { it > 0 }
            }
        }
        return null
    }

    fun download(release: AppRelease, file: File, onProgress: (Int) -> Unit) {
        get(release.version.downloadUrl) { response ->
            response.inputStream.use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var downloaded = 0L
                    var progress = 0
                    while (true) {
                        job.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        downloaded += count
                        if (downloaded > release.size) throw IOException()
                        output.write(buffer, 0, count)
                        val percent = (downloaded * 100 / release.size).toInt()
                        if (percent != progress) {
                            progress = percent
                            onProgress(percent)
                        }
                    }
                    if (downloaded != release.size) throw IOException()
                }
            }
        }
    }

    private inline fun <T> get(url: String, read: (HttpsURLConnection) -> T): T {
        val request = URL(url).openConnection() as HttpsURLConnection
        request.connectTimeout = 15_000
        request.readTimeout = 30_000
        request.setRequestProperty("User-Agent", "EVCam-Android")
        connection = request
        return try {
            job.ensureActive()
            if (request.responseCode != HttpsURLConnection.HTTP_OK) throw IOException()
            read(request)
        } finally {
            connection = null
            request.disconnect()
        }
    }

    private companion object {
        const val RELEASES = "https://api.github.com/repos/hyird/EVCam/releases"
    }
}
