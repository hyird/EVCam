package io.github.hyird.evcam.update

import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal interface UpdateOperations {
    val versionName: String
    suspend fun check(): AppRelease?
    suspend fun download(release: AppRelease, progress: (Int) -> Unit): File
    suspend fun verify(apk: File, release: AppRelease)
}

internal class InvalidApk : Exception()

internal class AndroidUpdateOperations(context: Context) : UpdateOperations {
    private val app = context.applicationContext

    @Suppress("DEPRECATION")
    private val installed = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
    override val versionName: String get() = installed.versionName ?: "未知"

    override suspend fun check(): AppRelease? = request { it.latestAfter(installed.longVersionCode) }

    override suspend fun download(release: AppRelease, progress: (Int) -> Unit): File = request { client ->
        // Keep the file available to FileProvider for manual installation.
        val root = app.getExternalFilesDir(null) ?: throw IOException()
        val dir = File(root, "updates")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException()
        val apk = client.download(release, dir) { percent ->
            launch(Dispatchers.Main) { progress(percent) }
        }
        ensureActive()
        if (!isValidUpdate(apk, release)) {
            apk.delete()
            throw InvalidApk()
        }
        apk
    }

    // Check again after the install dialog: the file is on external storage.
    override suspend fun verify(apk: File, release: AppRelease): Unit = request { client ->
        if (!client.matches(apk, release)) throw UpdateClient.InvalidDigest()
        if (!isValidUpdate(apk, release)) throw InvalidApk()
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

    private suspend fun <T> request(work: CoroutineScope.(UpdateClient) -> T): T = supervisorScope {
        val client = UpdateClient(coroutineContext.job)
        val worker = async(updateIo) { runInterruptible { work(client) } }
        try {
            worker.await()
        } finally {
            // A blocked read may ignore interruption. Don't queue its close behind it.
            if (!worker.isCompleted) withContext(NonCancellable + Dispatchers.IO) { client.disconnect() }
        }
    }

    private companion object {
        // A replacement activity can target the same APK while a cancelled download unwinds.
        val updateIo = Dispatchers.IO.limitedParallelism(1)
    }
}
