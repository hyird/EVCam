package io.github.hyird.evcam.permissions

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * 银河E5（E245）系统白名单配置助手。
 * 通过 ADB TCP 协议执行 assets 中的配置/恢复脚本。
 */
internal class SystemWhitelistHelper(private val context: Context, private val session: AdbSession) {
    fun executeWhitelistSetup() = executeScriptAsset(
        assetName = SCRIPT_ASSET_NAME,
        preparingMessage = "[INFO] 正在准备脚本文件...",
        prepareErrorMessage = "[ERROR] 无法准备脚本文件",
    )

    fun executeWhitelistRestore() = executeScriptAsset(
        assetName = RESTORE_SCRIPT_ASSET_NAME,
        preparingMessage = "[INFO] 正在准备恢复脚本...",
        prepareErrorMessage = "[ERROR] 无法准备恢复脚本",
    )

    private fun executeScriptAsset(
        assetName: String,
        preparingMessage: String,
        prepareErrorMessage: String,
    ): Boolean {
        session.log(preparingMessage)
        val scriptFile = File(context.cacheDir, assetName)
        return try {
            if (!copyScriptFromAssets(assetName, scriptFile)) {
                session.log(prepareErrorMessage)
                return false
            }
            session.log("[OK] 脚本已准备: ${scriptFile.absolutePath}")
            session.log("")
            AdbScriptExecutor(session.client, session::connect, session.log).executeWithRetry(scriptFile.absolutePath)
        } finally {
            if (scriptFile.exists()) scriptFile.delete()
        }
    }

    private fun copyScriptFromAssets(assetName: String, scriptFile: File): Boolean {
        return try {
            context.assets.open(assetName).use { input ->
                FileOutputStream(scriptFile).use { output ->
                    input.copyTo(output, bufferSize = 4096)
                    output.flush()
                }
            }
            scriptFile.setReadable(true, false)
            true
        } catch (error: IOException) {
            Log.e(TAG, "复制脚本文件失败", error)
            false
        }
    }

    companion object {
        private const val TAG = "SystemWhitelistHelper"
        private const val SCRIPT_ASSET_NAME = "add_evcam_config.sh"
        private const val RESTORE_SCRIPT_ASSET_NAME = "restore_evcam_config.sh"
    }
}
