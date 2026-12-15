package io.github.hyird.evcam.update

import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.io.File
import java.io.IOException

internal class VersionUpdateManager(
    context: Context,
    private val scope: CoroutineScope,
    private val onFailure: (String) -> Unit,
) {
    private val app = context.applicationContext
    private var active: Job? = null

    @Suppress("DEPRECATION")
    private val installed = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
    val versionName: String get() = installed.versionName ?: "未知"

    fun checkUpdate(onResult: (AppRelease?) -> Unit) {
        submit(onResult) { it.latestAfter(installed.longVersionCode) }
    }

    fun downloadApk(release: AppRelease, onProgress: (Int) -> Unit, onReady: (File) -> Unit) {
        submit(onReady) { releases ->
            // The existing ADB installer needs a shell-readable path outside internal storage.
            val root = app.getExternalFilesDir(null) ?: throw IOException()
            val dir = File(root, "updates")
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException()
            val apk = releases.download(release, dir) { percent ->
                launch(Dispatchers.Main) { onProgress(percent) }
            }
            ensureActive()
            if (!isValidUpdate(apk, release)) {
                apk.delete()
                throw InvalidApk()
            }
            apk
        }
    }

    // Check again after the install dialog: the file is on external storage.
    fun installIfValid(apk: File, release: AppRelease, install: (File) -> Unit) {
        submit(install) { client ->
            if (!client.matches(apk, release)) throw UpdateClient.InvalidDigest()
            if (!isValidUpdate(apk, release)) throw InvalidApk()
            apk
        }
    }

    @Suppress("DEPRECATION")
    private fun isValidUpdate(apk: File, release: AppRelease): Boolean {
        val candidate = app.packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            ?: return false
        if (candidate.packageName != app.packageName || candidate.versionName != release.versionName ||
            candidate.longVersionCode != release.versionCode || candidate.longVersionCode <= installed.longVersionCode
        ) return false
        val trusted = installed.signingInfo?.apkContentsSigners ?: return false
        val signers = candidate.signingInfo?.apkContentsSigners ?: return false
        return trusted.isNotEmpty() && trusted.toSet() == signers.toSet()
    }

    private fun <T> submit(onResult: (T) -> Unit, work: CoroutineScope.(UpdateClient) -> T) {
        if (active?.isActive == true) return
        active = scope.launch {
            fun fail(message: String) {
                ensureActive()
                onFailure(message)
            }

            val result = try {
                coroutineScope {
                    val request = UpdateClient(coroutineContext.job)
                    val worker = async(updateIo) { runInterruptible { work(request) } }
                    try {
                        worker.await()
                    } finally {
                        // A blocked read may ignore interruption. Don't queue its close behind it.
                        if (!worker.isCompleted) {
                            withContext(NonCancellable + Dispatchers.IO) { request.disconnect() }
                        }
                    }
                }
            } catch (_: UpdateClient.InvalidDigest) {
                return@launch fail("安装包校验失败，请重新下载")
            } catch (_: InvalidApk) {
                return@launch fail("安装包无效，或包名、版本、签名不匹配")
            } catch (_: JSONException) {
                return@launch fail("无法解析更新信息")
            } catch (_: IOException) {
                return@launch fail("更新失败，请检查网络和存储空间")
            } catch (_: SecurityException) {
                return@launch fail("无法访问更新文件")
            }
            ensureActive()
            onResult(result)
        }
    }

    fun cancel() {
        active?.cancel()
    }

    private class InvalidApk : Exception()

    private companion object {
        // A replacement activity can target the same APK while a cancelled download unwinds.
        val updateIo = Dispatchers.IO.limitedParallelism(1)
    }
}
