package io.github.hyird.evcam.platform.storage

import android.content.Context
import android.os.Environment
import android.os.SystemClock
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.log.AppLog
import java.io.BufferedReader
import java.io.File
import java.io.FileReader

internal object UsbStorageDetector {
    private const val TAG = "UsbStorageDetector"
    private val usbRootPattern = Regex("/storage/[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}")
    private val roots = UsbRootCache(SystemClock::elapsedRealtime)

    fun clearCache() = roots.clear()

    fun availableUsbVideoDir(context: Context, storage: SettingsSnapshot.Storage, childDirName: String): File? =
        appDirectory(context, usbRoot(context, storage), Environment.DIRECTORY_MOVIES, childDirName)

    fun availableUsbPhotoDir(context: Context, storage: SettingsSnapshot.Storage, childDirName: String): File? =
        appDirectory(context, usbRoot(context, storage), Environment.DIRECTORY_PICTURES, childDirName)

    private fun appDirectory(context: Context, root: File?, type: String, childDirName: String): File? {
        if (root == null) return null
        val appDir = File(root, "Android/data/${context.packageName}/files/$type")
        if (!ensureWritableDirectory(appDir)) return null
        return File(appDir, childDirName)
    }

    fun debugInfo(context: Context, storage: SettingsSnapshot.Storage, videoDirName: String): List<String> = buildList {
        add("=== /proc/mounts ===")
        addAll(storageMountPoints().ifEmpty { listOf("未发现 /storage 挂载点") })
        add("=== getExternalFilesDirs ===")
        context.getExternalFilesDirs(null).forEachIndexed { index, dir ->
            add("[$index] ${if (index == 0) "内部" else "外部"}: ${dir?.absolutePath ?: "不可用"}")
        }
        val root = usbRoot(context, storage)
        val appDir = appDirectory(context, root, Environment.DIRECTORY_MOVIES, videoDirName)
        add("自定义路径: ${storage.customUsbPath ?: "未设置"}")
        add("上次检测: ${storage.detectedUsbPath ?: "无"}")
        add("挂载路径: ${root?.absolutePath ?: "未检测到"}")
        add("应用目录: ${appDir?.absolutePath ?: "不可用"}")
    }

    private fun usbRoot(context: Context, storage: SettingsSnapshot.Storage) = roots.resolve(
        storage,
        external = { sdCardFromExternalFilesDirs(context) },
        mounts = ::sdCardFromMounts,
        remember = { StorageLocationSettings.rememberUsbPath(context, storage, it) },
    )

    private fun sdCardFromMounts(): File? = runCatching {
        BufferedReader(FileReader("/proc/mounts")).useLines { lines ->
            lines.mapNotNull { line ->
                val mountPoint = line.split(Regex("\\s+")).getOrNull(1) ?: return@mapNotNull null
                if (!usbRootPattern.matches(mountPoint)) return@mapNotNull null
                File(mountPoint).takeIf(::isReadableDirectory)
            }.firstOrNull()
        }
    }.onFailure { AppLog.w(TAG, "read /proc/mounts failed", it) }.getOrNull()

    private fun sdCardFromExternalFilesDirs(context: Context): File? = runCatching {
        context.getExternalFilesDirs(null)
            ?.drop(1)
            ?.asSequence()
            ?.filterNotNull()
            ?.mapNotNull { dir -> usbRootFromAppDir(dir.absolutePath) }
            ?.firstOrNull { isReadableDirectory(it) }
    }.onFailure { AppLog.w(TAG, "getExternalFilesDirs USB detection failed", it) }.getOrNull()

    private fun usbRootFromAppDir(path: String): File? {
        val index = path.indexOf("/Android/data/")
        if (index <= 0) return null
        val rootPath = path.substring(0, index)
        return if (usbRootPattern.matches(rootPath)) File(rootPath) else null
    }

    private fun storageMountPoints(): List<String> = runCatching {
        BufferedReader(FileReader("/proc/mounts")).useLines { lines ->
            lines.mapNotNull { line ->
                val mountPoint = line.split(Regex("\\s+")).getOrNull(1) ?: return@mapNotNull null
                if (!mountPoint.startsWith("/storage/")) return@mapNotNull null
                val marker = when {
                    mountPoint.contains("emulated") -> " [内部]"
                    usbRootPattern.matches(mountPoint) -> " [U盘]"
                    else -> ""
                }
                mountPoint + marker
            }.toList()
        }
    }.getOrDefault(emptyList())

    private fun ensureWritableDirectory(dir: File): Boolean =
        (dir.exists() || dir.mkdirs()) && dir.isDirectory && dir.canWrite()
}
