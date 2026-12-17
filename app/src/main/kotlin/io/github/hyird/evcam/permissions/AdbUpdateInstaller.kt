package io.github.hyird.evcam.permissions

import android.content.Context
import android.util.Log
import io.github.hyird.evcam.update.AdbApkInstaller
import io.github.hyird.evcam.update.AppRelease
import kotlinx.coroutines.runInterruptible
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.GeneralSecurityException

internal class AdbUpdateInstaller(context: Context) {
    private val app = context.applicationContext

    suspend fun install(apk: File, release: AppRelease, onLog: (String) -> Unit): Boolean =
        AdbSession.execute(app, onLog) {
            log("=== ADB 安装更新 ===")
            try {
                if (!runInterruptible { connect() }) return@execute false
                client.setReadTimeout(INSTALL_TIMEOUT_MS)
                AdbApkInstaller(client::executeShellCommand, log).install(apk, release, userId)
            } catch (_: SocketTimeoutException) {
                log("✗ ADB 超时，请检查应用版本后再重试")
                false
            } catch (error: IOException) {
                log("✗ ADB 安装失败，${error.message}")
                Log.e(TAG, "ADB install failed", error)
                false
            } catch (error: GeneralSecurityException) {
                log("✗ ADB 认证失败")
                Log.e(TAG, "ADB authentication failed", error)
                false
            }
        }

    private companion object {
        const val INSTALL_TIMEOUT_MS = 120_000
        const val TAG = "AdbUpdateInstaller"
    }
}
