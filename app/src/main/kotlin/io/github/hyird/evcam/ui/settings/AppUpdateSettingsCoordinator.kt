package io.github.hyird.evcam.ui.settings

import android.content.Intent
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import io.github.hyird.evcam.R
import io.github.hyird.evcam.evcam
import io.github.hyird.evcam.permissions.AdbUpdateInstaller
import io.github.hyird.evcam.update.InstallMethod
import io.github.hyird.evcam.update.UpdateState
import io.github.hyird.evcam.update.VersionUpdateManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

internal class AppUpdateSettingsCoordinator(
    private val activity: SettingsActivity,
    private val cards: SettingsCardFactory,
) {
    private val updates = VersionUpdateManager(
        context = activity,
        coordinator = activity.evcam.updates,
        scope = activity.lifecycleScope,
        acquireRecording = {
            requireForeground()
            activity.evcam.media.recording.acquire()
        },
        installByAdb = AdbUpdateInstaller(activity)::install,
        installManually = ::openInstaller,
    )
    private var dialog: AlertDialog? = null
    private var progressBar: LinearProgressIndicator? = null
    private var installLog: InstallLog? = null

    private class InstallLog(val output: TextView, val scroll: ScrollView, val close: View)

    init {
        // Rendering may stop while the installer owns the foreground. The operation itself
        // belongs to the activity, not to this collector or an individual dialog.
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    updates.state.collect { render(it) }
                } finally {
                    closeDialog()
                }
            }
        }
    }

    fun versionName(): String = updates.versionName
    fun checkUpdate() = updates.checkUpdate()

    private fun closeDialog() {
        dialog?.dismiss()
        dialog = null
        progressBar = null
        installLog = null
    }

    private fun render(state: UpdateState) {
        if (activity.isFinishing) return
        if (state !is UpdateState.Downloading && state !is UpdateState.AdbInstall) closeDialog()
        when (state) {
            UpdateState.Idle, UpdateState.ManualInstall -> Unit
            UpdateState.Checking -> Toast.makeText(activity, "正在检查更新...", Toast.LENGTH_SHORT).show()
            is UpdateState.Available -> showOffer(state)
            is UpdateState.Downloading -> showDownload(state)
            is UpdateState.Ready -> showInstallChoice(state)
            UpdateState.Preparing -> dialog = MaterialAlertDialogBuilder(activity)
                .setTitle("准备安装")
                .setMessage("正在校验安装包并等待录像收尾…")
                .setCancelable(false)
                .show()
            is UpdateState.AdbInstall -> showAdbInstall(state)
            is UpdateState.Notice -> {
                Toast.makeText(activity, state.message, Toast.LENGTH_LONG).show()
                updates.dismiss(state)
            }
        }
    }

    private fun showOffer(offer: UpdateState.Available) {
        val release = offer.release
        val message = buildString {
            append("当前版本：v${versionName()}\n")
            append("最新版本：v${release.versionName}\n")
            if (release.notes.isNotBlank()) append("\n更新说明：\n${release.notes}")
            append("\n\n是否下载更新？")
        }
        dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("发现新版本")
            .setMessage(message)
            .setPositiveButton("下载更新") { _, _ -> updates.download(offer) }
            .setNegativeButton("稍后再说") { _, _ -> updates.dismiss(offer) }
            .setOnCancelListener { updates.dismiss(offer) }
            .show()
    }

    private fun showDownload(state: UpdateState.Downloading) {
        progressBar?.let {
            it.progress = state.percent
            return
        }
        closeDialog()
        val builder = MaterialAlertDialogBuilder(activity)
        val bar = LinearProgressIndicator(builder.context).apply {
            max = 100
            progress = state.percent
        }
        progressBar = bar
        val content = LinearLayout(builder.context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(4))
            addView(TextView(builder.context).apply {
                setTextAppearance(R.style.MaterialAlertDialog_Cam_Body)
                text = "正在下载 EVCam v${state.offer.release.versionName}..."
            })
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(16)
            })
        }
        dialog = builder
            .setTitle("下载更新")
            .setView(content)
            .setCancelable(false)
            .setNegativeButton("取消") { _, _ -> updates.cancelDownload(state.offer) }
            .show()
    }

    private fun showInstallChoice(ready: UpdateState.Ready) {
        dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("下载完成")
            .setMessage("EVCam v${ready.release.versionName} 已下载完成。\n\n文件位置：${ready.apk.absolutePath}\n\n安装期间将暂停录像，请选择安装方式：")
            .setPositiveButton("ADB 安装") { _, _ -> updates.install(ready, InstallMethod.ADB) }
            .setNeutralButton("手动安装") { _, _ -> updates.install(ready, InstallMethod.MANUAL) }
            .setNegativeButton("关闭") { _, _ -> updates.dismiss(ready) }
            .setOnCancelListener { updates.dismiss(ready) }
            .show()
    }

    private fun showAdbInstall(state: UpdateState.AdbInstall) {
        val log = installLog ?: createInstallLog()
        log.output.text = if (state.success == false) state.log + "ADB 安装失败，请尝试手动安装" else state.log
        log.scroll.post { if (log.scroll.isAttachedToWindow) log.scroll.fullScroll(View.FOCUS_DOWN) }
        log.close.isEnabled = state.success != null
        if (log.close.isEnabled) log.close.setOnClickListener { updates.dismiss(state) }
    }

    private fun createInstallLog(): InstallLog {
        closeDialog()
        val builder = MaterialAlertDialogBuilder(activity)
        val log = TextView(builder.context).apply {
            setPadding(dp(24), dp(12), dp(24), dp(12))
            textSize = 16f
            typeface = Typeface.MONOSPACE
            setTextColor(ContextCompat.getColor(activity, R.color.settings_title_primary))
        }
        val scroll = ScrollView(builder.context).apply { addView(log) }
        val window = builder
            .setTitle("ADB 安装更新")
            .setView(scroll)
            .setCancelable(false)
            .setNegativeButton("关闭", null)
            .show()
        dialog = window
        return InstallLog(log, scroll, window.getButton(AlertDialog.BUTTON_NEGATIVE)).also { installLog = it }
    }

    private fun requireForeground() {
        if (activity.isFinishing || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            throw CancellationException("Settings left the foreground before installation")
        }
    }

    private suspend fun openInstaller(apk: File) {
        val uri = withContext(Dispatchers.IO) {
            try {
                FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apk)
            } catch (error: IllegalArgumentException) {
                throw IOException("APK unavailable to FileProvider", error)
            }
        }
        requireForeground()
        // This page is created asynchronously, possibly after STARTED. Register for just this
        // launch; a stale result from a destroyed activity cannot complete a later installation.
        val returned = CompletableDeferred<Unit>()
        val launcher = activity.activityResultRegistry.register(
            "evcam.install.${UUID.randomUUID()}",
            ActivityResultContracts.StartActivityForResult(),
        ) { returned.complete(Unit) }
        try {
            // NEW_TASK would report cancellation immediately instead of waiting for the installer.
            launcher.launch(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
            returned.await()
            activity.lifecycle.withResumed { Unit }
        } finally {
            launcher.unregister()
        }
    }

    private fun dp(value: Int): Int = cards.dp(value)
}
