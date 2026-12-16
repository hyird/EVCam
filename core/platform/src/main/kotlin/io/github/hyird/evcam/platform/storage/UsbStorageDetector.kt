package io.github.hyird.evcam.platform.storage

import android.content.Context
import android.os.Environment
import android.os.SystemClock
import io.github.hyird.evcam.platform.log.AppLog
import java.io.BufferedReader
import java.io.File
import java.io.FileReader

internal object UsbStorageDetector {
    private const val TAG = "UsbStorageDetector"
    private const val POSITIVE_CACHE_VALIDITY_MS = 30_000L
    private const val NEGATIVE_CACHE_VALIDITY_MS = 5_000L
    private val usbRootPattern = Regex("/storage/[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}")
    private val cacheLock = Any()
    private var cachedUsbRoot: File? = null
    private var validUntil = 0L
    private var generation = 0L

    fun clearCache() {
        synchronized(cacheLock) {
            cachedUsbRoot = null
            validUntil = 0L
            generation++
        }
    }

    fun availableUsbVideoDir(context: Context, childDirName: String): File? =
        appDirectory(context, Environment.DIRECTORY_MOVIES, childDirName)

    fun availableUsbPhotoDir(context: Context, childDirName: String): File? =
        appDirectory(context, Environment.DIRECTORY_PICTURES, childDirName)

    private fun appDirectory(context: Context, type: String, childDirName: String): File? {
        val root = usbRoot(context) ?: return null
        val appDir = File(root, "Android/data/${context.packageName}/files/$type")
        if (!ensureWritableDirectory(appDir)) return null
        return File(appDir, childDirName)
    }

    fun debugInfo(context: Context, videoDirName: String): List<String> = buildList {
        add("=== /proc/mounts ===")
        addAll(storageMountPoints().ifEmpty { listOf("未发现 /storage 挂载点") })
        add("=== getExternalFilesDirs ===")
        context.getExternalFilesDirs(null).forEachIndexed { index, dir ->
            add("[$index] ${if (index == 0) "内部" else "外部"}: ${dir?.absolutePath ?: "不可用"}")
        }
        add("自定义路径: ${StorageLocationSettings.customUsbPath(context) ?: "未设置"}")
        add("上次检测: ${StorageLocationSettings.lastDetectedUsbPath(context) ?: "无"}")
        add("挂载路径: ${usbRoot(context)?.absolutePath ?: "未检测到"}")
        add("应用目录: ${availableUsbVideoDir(context, videoDirName)?.absolutePath ?: "不可用"}")
    }

    private fun usbRoot(context: Context): File? {
        val (cachedRoot, cacheHit) = synchronized(cacheLock) {
            if (SystemClock.elapsedRealtime() < validUntil) cachedUsbRoot to true else null to false
        }
        if (cacheHit) {
            if (cachedRoot == null || isReadableDirectory(cachedRoot)) return cachedRoot
            clearCache()
        }
        val before = synchronized(cacheLock) { generation }
        // Never block a mount broadcast on a volume query. A result from before
        // an eject must not repopulate the cache after the broadcast.
        val custom = StorageLocationSettings.customUsbPath(context)?.let(::File)?.takeIf(::isReadableDirectory)
        val previous = if (custom == null) StorageLocationSettings.lastDetectedUsbPath(context) else null
        // Ask Android to provision the app-specific directory before attempting
        // a mount-table fallback on head units that omit the removable volume.
        val detected = custom ?: sdCardFromExternalFilesDirs(context)
            ?: previous?.let(::File)?.takeIf(::isReadableDirectory)
            ?: sdCardFromMounts()
        synchronized(cacheLock) {
            if (before != generation) return null
            // Publish the fallback hint under the same generation guard as the cache.
            // Preferences were loaded above; apply() queues the disk write asynchronously.
            if (custom == null && previous != detected?.absolutePath) {
                StorageLocationSettings.setLastDetectedUsbPath(context, detected?.absolutePath)
            }
            cachedUsbRoot = detected
            val ttl = if (detected != null) POSITIVE_CACHE_VALIDITY_MS else NEGATIVE_CACHE_VALIDITY_MS
            validUntil = SystemClock.elapsedRealtime() + ttl
        }
        return detected
    }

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

    private fun isReadableDirectory(dir: File): Boolean = dir.exists() && dir.isDirectory && dir.canRead()

    private fun ensureWritableDirectory(dir: File): Boolean =
        (dir.exists() || dir.mkdirs()) && dir.isDirectory && dir.canWrite()
}
