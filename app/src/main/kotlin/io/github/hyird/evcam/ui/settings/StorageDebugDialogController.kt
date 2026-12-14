package io.github.hyird.evcam.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import io.github.hyird.evcam.R
import io.github.hyird.evcam.domain.settings.SettingsCategory
import io.github.hyird.evcam.platform.storage.StorageLocationSettings
import io.github.hyird.evcam.platform.storage.StoragePathHelper
import io.github.hyird.evcam.service.CameraServiceCommands
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal class StorageDebugDialogController(
    private val activity: SettingsActivity,
    private val cards: SettingsCardFactory,
) {
    private var pathCheck: Job? = null

    private suspend fun detectionInfo(context: Context): String {
        StoragePathHelper.clearCache()
        val usbDir = StoragePathHelper.availableUsbMount(context)
        currentCoroutineContext().ensureActive()
        val fallback = usbDir == null && StoragePathHelper.preferredLocation(context) == StoragePathHelper.StorageLocation.USB
        return buildString {
            append("=== 存储权限状态 ===\n")
            append("所有文件访问权限: ")
            append(if (PermissionStatusChecker.hasAllFilesAccess()) "已授权 ✓\n" else "未授权 ✗\n")
            append("媒体读取权限: ")
            append(if (PermissionStatusChecker.hasMediaPermissions(context)) "已授权 ✓\n" else "未授权 ✗\n")
            append("\n=== 当前检测 ===\n")
            append(if (usbDir != null) "已检测到U盘 ✓\n" else "未检测到U盘 ✗\n")
            append("U盘写入目录: ${usbDir?.absolutePath ?: "不可用"}\n")
            append("是否回退内部存储: ${if (fallback) "是" else "否"}\n")
            append("\n")
            StoragePathHelper.storageDebugInfo(context).forEach { append(it).append('\n') }
        }
    }

    suspend fun show(onPathChanged: () -> Unit) {
        pathCheck?.cancel()
        val info = withContext(Dispatchers.IO) { detectionInfo(activity.applicationContext) }
        if (activity.isFinishing) return
        AlertDialog.Builder(activity)
            .setTitle("存储设备检测信息")
            .setMessage(info)
            .setPositiveButton("确定", null)
            .setNeutralButton("复制") { _, _ ->
                val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("存储检测信息", info))
                Toast.makeText(activity, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("手动设置路径") { _, _ -> showManualUsbPathDialog(onPathChanged) }
            .show()
    }

    private fun showManualUsbPathDialog(onPathChanged: () -> Unit) {
        val input = EditText(activity).apply {
            hint = "例如: /storage/ABCD-1234"
            setSingleLine(true)
            setText(StorageLocationSettings.customUsbPath(activity).orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(activity, R.color.text_secondary))
            setPadding(cards.dp(16), cards.dp(8), cards.dp(16), cards.dp(8))
        }
        AlertDialog.Builder(activity)
            .setTitle("手动设置U盘路径")
            .setMessage("自动检测失败时可手动输入U盘挂载路径。\n\n常见格式：/storage/XXXX-XXXX\n留空表示使用自动检测。")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val path = input.text?.toString()?.trim().orEmpty()
                StorageLocationSettings.setCustomUsbPath(activity, path)
                StoragePathHelper.clearCache()
                CameraServiceCommands.notifySettingsChanged(activity, SettingsCategory.STORAGE)
                onPathChanged()
                if (path.isBlank()) {
                    Toast.makeText(activity, "已清除自定义路径", Toast.LENGTH_SHORT).show()
                } else {
                    pathCheck = activity.homeScope.launch {
                        val warning = withContext(Dispatchers.IO) { pathStatus(File(path)) }
                        Toast.makeText(activity, warning, Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun pathStatus(dir: File): String = when {
        !dir.exists() -> "路径不存在，但已保存"
        !dir.isDirectory -> "路径不是目录，但已保存"
        !dir.canRead() -> "路径不可读，但已保存"
        !dir.canWrite() -> "路径不可写，但已保存"
        else -> "U盘路径已设置"
    }
}
