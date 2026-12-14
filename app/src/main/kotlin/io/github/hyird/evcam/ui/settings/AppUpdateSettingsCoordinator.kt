package io.github.hyird.evcam.ui.settings

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.hyird.evcam.R
import io.github.hyird.evcam.permissions.AdbPermissionHelper
import io.github.hyird.evcam.update.AppRelease
import io.github.hyird.evcam.update.ReleaseVersion
import io.github.hyird.evcam.update.VersionUpdateManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal class AppUpdateSettingsCoordinator(
    private val activity: SettingsActivity,
    private val cards: SettingsCardFactory,
) : DefaultLifecycleObserver {
    private var dialog: AlertDialog? = null
    private val updateManager = VersionUpdateManager(activity, activity.lifecycleScope) { message ->
        dialog?.dismiss()
        if (!activity.isFinishing) Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

    init {
        activity.lifecycle.addObserver(this)
    }

    override fun onDestroy(owner: LifecycleOwner) {
        dialog?.dismiss()
    }

    fun versionName(): String = updateManager.versionName

    fun checkUpdate() {
        Toast.makeText(activity, "正在检查更新...", Toast.LENGTH_SHORT).show()
        updateManager.checkUpdate result@{ release ->
            if (activity.isFinishing) return@result
            if (release == null) {
                Toast.makeText(activity, "已是最新版本：v${versionName()}", Toast.LENGTH_SHORT).show()
                return@result
            }
            val message = buildString {
                append("当前版本：v${versionName()}\n")
                append("最新版本：v${release.version.name}\n")
                if (release.notes.isNotBlank()) append("\n更新说明：\n${release.notes}")
                append("\n\n是否下载更新？")
            }
            dialog = MaterialAlertDialogBuilder(activity, R.style.Theme_Cam_MaterialAlertDialog)
                .setTitle("发现新版本")
                .setMessage(message)
                .setPositiveButton("下载更新") { _, _ -> downloadUpdate(release) }
                .setNegativeButton("稍后再说", null)
                .show()
        }
    }

    private fun downloadUpdate(release: AppRelease) {
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(4))
            addView(TextView(activity).apply {
                text = "正在下载 EVCam v${release.version.name}..."
                setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            })
            addView(progressBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(16)
            })
        }
        dialog = MaterialAlertDialogBuilder(activity, R.style.Theme_Cam_MaterialAlertDialog)
            .setTitle("下载更新")
            .setView(content)
            .setCancelable(false)
            .setNegativeButton("取消") { _, _ -> updateManager.cancel() }
            .show()

        updateManager.downloadApk(release, onProgress = { progressBar.progress = it }) { apk ->
            dialog?.dismiss()
            if (!activity.isFinishing) showInstallDialog(apk, release.version)
        }
    }

    private fun showInstallDialog(apk: File, version: ReleaseVersion) {
        dialog = MaterialAlertDialogBuilder(activity, R.style.Theme_Cam_MaterialAlertDialog)
            .setTitle("下载完成")
            .setMessage("EVCam v${version.name} 已下载完成。\n\n文件位置：${apk.absolutePath}\n\n请选择安装方式：")
            .setPositiveButton("ADB 安装") { _, _ ->
                updateManager.installIfValid(apk, version, ::installByAdb)
            }
            .setNeutralButton("手动安装") { _, _ ->
                updateManager.installIfValid(apk, version, ::installManually)
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun installByAdb(apkFile: File) {
        if (activity.isFinishing) return
        val scrollView = ScrollView(activity)
        val logView = TextView(activity).apply {
            setPadding(dp(16), dp(12), dp(16), dp(12))
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }
        scrollView.addView(logView)
        val installDialog = MaterialAlertDialogBuilder(activity, R.style.Theme_Cam_MaterialAlertDialog)
            .setTitle("ADB 安装更新")
            .setView(scrollView)
            .setCancelable(false)
            .setNegativeButton("关闭", null)
            .show()
        dialog = installDialog
        installDialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false

        activity.lifecycleScope.launch {
            val success = AdbPermissionHelper(activity).installApk(apkFile.absolutePath) { message ->
                if (!installDialog.isShowing) return@installApk
                logView.append(message + "\n")
                scrollView.post { if (installDialog.isShowing) scrollView.fullScroll(View.FOCUS_DOWN) }
            }
            if (!installDialog.isShowing) return@launch
            installDialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = true
            if (!success) Toast.makeText(activity, "ADB 安装失败，请尝试手动安装", Toast.LENGTH_LONG).show()
        }
    }

    private fun installManually(apkFile: File) {
        if (activity.isFinishing) return
        activity.lifecycleScope.launch {
            try {
                val uri = withContext(Dispatchers.IO) {
                    FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apkFile)
                }
                if (activity.isFinishing) return@launch
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activity.startActivity(intent)
            } catch (_: android.content.ActivityNotFoundException) {
                Toast.makeText(activity, "未找到安装器", Toast.LENGTH_LONG).show()
            } catch (_: SecurityException) {
                Toast.makeText(activity, "请允许 EVCam 安装应用", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun dp(value: Int): Int = cards.dp(value)
}
