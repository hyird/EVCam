package io.github.hyird.evcam.permissions

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * 银河E5（E245）系统白名单配置助手。
 * 通过 ADB TCP 协议执行 assets 中的配置/恢复脚本。
 */
class SystemWhitelistHelper(context: Context) {
    private val context = context.applicationContext

    suspend fun executeWhitelistSetup(onLog: (String) -> Unit) = executeScriptAsset(
        assetName = SCRIPT_ASSET_NAME,
        preparingMessage = "[INFO] 正在准备脚本文件...",
        prepareErrorMessage = "[ERROR] 无法准备脚本文件",
        onLog = onLog,
    )

    suspend fun executeWhitelistRestore(onLog: (String) -> Unit) = executeScriptAsset(
        assetName = RESTORE_SCRIPT_ASSET_NAME,
        preparingMessage = "[INFO] 正在准备恢复脚本...",
        prepareErrorMessage = "[ERROR] 无法准备恢复脚本",
        onLog = onLog,
    )

    private suspend fun executeScriptAsset(
        assetName: String,
        preparingMessage: String,
        prepareErrorMessage: String,
        onLog: (String) -> Unit,
    ): Boolean {
        withContext(Dispatchers.Main.immediate) { onLog(preparingMessage) }
        return withContext(Dispatchers.IO) {
            val scriptFile = copyScriptFromAssets(assetName)
            if (scriptFile == null) {
                withContext(Dispatchers.Main.immediate) { onLog(prepareErrorMessage) }
                return@withContext false
            }
            try {
                withContext(Dispatchers.Main.immediate) {
                    onLog("[OK] 脚本已准备: ${scriptFile.absolutePath}")
                    onLog("")
                }
                AdbPermissionHelper(context).executeScriptFile(scriptFile.absolutePath, onLog)
            } finally {
                if (scriptFile.exists()) scriptFile.delete()
            }
        }
    }

    private fun copyScriptFromAssets(assetName: String): File? {
        val scriptFile = File(context.cacheDir, assetName)
        return try {
            context.assets.open(assetName).use { input ->
                FileOutputStream(scriptFile).use { output ->
                    input.copyTo(output, bufferSize = 4096)
                    output.flush()
                }
            }
            scriptFile.setReadable(true, false)
            scriptFile
        } catch (error: IOException) {
            Log.e(TAG, "复制脚本文件失败", error)
            null
        }
    }

    companion object {
        private const val TAG = "SystemWhitelistHelper"
        private const val SCRIPT_ASSET_NAME = "add_evcam_config.sh"
        private const val RESTORE_SCRIPT_ASSET_NAME = "restore_evcam_config.sh"
    }
}
