package io.github.hyird.evcam.ui.settings

import android.graphics.Typeface
import android.os.Build
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.hyird.evcam.R
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.domain.settings.SettingsSnapshot.CameraMapping
import io.github.hyird.evcam.log.LogUploadClient
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.service.keepalive.KeepAliveStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale

class GeneralSettingsSection(
    private val activity: SettingsActivity,
    private val cards: SettingsCardFactory,
) {
    private val appUpdates = AppUpdateSettingsCoordinator(activity, cards)
    private var exportJob: Job? = null
    private var uploadJob: Job? = null

    fun versionCard(): View = cards.entryCard(
        title = "版本信息",
        subtitle = "EVCam\n版本：${appUpdates.versionName()}\n包名：${activity.packageName}",
        buttonText = "检查 →",
        onClick = { appUpdates.checkUpdate() }
    )

    fun keepAliveStatusCard(): View {
        val row = cards.cardRow()
        val texts = cards.cardTexts("保活状态", "正在读取保活状态…", 0)
        fun refresh() {
            texts.subtitleView.text = KeepAliveStatus.summary(activity.applicationContext)
        }
        row.addView(texts)
        row.addView(cards.actionButton("刷新", ::refresh, minWidthDp = 168, minHeightDp = 88))
        activity.bind(activity.settings.persistence) { refresh() }
        return row
    }

    fun logExportCard(): View {
        val row = cards.cardRow()
        row.addView(cards.cardTexts(
            title = "诊断日志",
            subtitle = "保存或上传本次运行日志（含底层渲染、编码与存储指标），便于排查问题",
            subtitleEndPaddingDp = 16,
        ))
        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val saveButton = cards.actionButton("保存", ::saveLogs, minWidthDp = 148, minHeightDp = 88).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = cards.dp(12)
            }
        }
        lateinit var uploadButton: TextView
        uploadButton = cards.actionButton("上传", { uploadLogs(uploadButton) }, minWidthDp = 148, minHeightDp = 88)
        actions.addView(saveButton)
        actions.addView(uploadButton)
        row.addView(actions)
        return row
    }

    fun vehicleModelCard(): View {
        val models = SettingsSnapshot.vehicleModels
        val container = cards.cardContainer()
        val row = cards.cardRow(bottomMarginDp = 0)
        val texts = cards.cardTexts("车型配置", "")
        val customMappingPanel = buildCustomMappingPanel()
        val dropdown = cards.dropdownField(
            title = "车型配置",
            labels = models.map { it.label },
            selectedIndex = 0,
            onSelected = { position -> activity.settings.setModelId(models[position].id) },
            widthDp = 290,
        )
        activity.bind(activity.settings.vehicle) { selection ->
            val model = selection.resolve()
            dropdown.select(models.indexOfFirst { it.id == model.id })
            texts.subtitleView.text = with(model.mapping) {
                "${model.label}\n前:$front 后:$back 左:$left 右:$right\n更改映射后自动重新连接受影响的摄像头，预览布局不变。"
            }
            customMappingPanel.visibility = if (model.id == SettingsSnapshot.MODEL_CUSTOM) View.VISIBLE else View.GONE
        }
        row.addView(texts)
        row.addView(dropdown)
        row.setOnClickListener { dropdown.performClick() }

        container.addView(row)
        container.addView(customMappingPanel)
        return container
    }

    private fun buildCustomMappingPanel(): LinearLayout {
        val dp = { v: Int -> (v * activity.resources.displayMetrics.density + 0.5f).toInt() }

        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(16), 0, 0)
        }

        val inputs = mutableListOf<EditText>()

        val grid = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        for (label in listOf("前", "后", "左", "右")) {
            val item = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(12)
                }
            }

            val tv = TextView(activity).apply {
                text = label
                textSize = 17f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(ContextCompat.getColor(activity, R.color.settings_title_primary))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(8)
                }
            }

            val input = EditText(activity).apply {
                textSize = 17f
                inputType = InputType.TYPE_CLASS_NUMBER
                gravity = Gravity.CENTER
                minWidth = dp(56)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = ContextCompat.getDrawable(activity, R.drawable.settings_field_bg)
                setTextColor(ContextCompat.getColor(activity, R.color.settings_title_primary))
                layoutParams = LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            inputs.add(input)

            item.addView(tv)
            item.addView(input)
            grid.addView(item)
        }

        activity.bind(activity.settings.vehicle.map { it.customMapping }.distinctUntilChanged()) { mapping ->
            inputs[0].setText(mapping.front)
            inputs[1].setText(mapping.back)
            inputs[2].setText(mapping.left)
            inputs[3].setText(mapping.right)
        }
        panel.addView(grid)
        panel.addView(cards.actionButton("应用映射", {
            val missing = inputs.firstOrNull { it.text.isBlank() }
            if (missing != null) {
                missing.requestFocus()
                missing.error = "请输入摄像头 ID"
            } else {
                val next = CameraMapping(
                    front = inputs[0].text.toString(),
                    back = inputs[1].text.toString(),
                    left = inputs[2].text.toString(),
                    right = inputs[3].text.toString(),
                )
                activity.settings.setCustomMapping(next)
            }
        }, minWidthDp = 140, minHeightDp = 72))
        return panel
    }

    fun startupSwitchCard(): View {
        var latestRevision = 0L
        val card = cards.switchCard(
            title = "开机自启动",
            subtitle = "车机开机后自动启动 EVCam",
            checked = false,
        ) { enabled ->
            val commit = activity.settings.setAutoStartOnBoot(enabled)
            latestRevision = commit.revision
            activity.homeScope.launch {
                if (commit.await().isFailure && latestRevision == commit.revision) {
                    Toast.makeText(activity, "开机自启动设置保存失败，后台恢复已停用", Toast.LENGTH_LONG).show()
                }
            }
        }
        activity.bind(activity.settings.startup) { card.toggle.isChecked = it.autoStartOnBoot }
        return card
    }

    fun recordingSwitchCard(): View {
        val card = cards.switchCard(
            title = "自动录制",
            subtitle = "立即生效，应用启动时也会自动录制。手动停止后，本次行程不再自动恢复。",
            checked = false,
            onCheckedChange = activity.settings::setAutoStartRecording,
        )
        activity.bind(activity.settings.startup) { card.toggle.isChecked = it.autoStartRecording }
        return card
    }

    private fun saveLogs() {
        if (exportJob?.isActive == true) return
        exportJob = activity.homeScope.launch {
            AppLog.i(TAG, "manual log export requested")
            val file = AppLog.exportCurrentLogs(activity.applicationContext)
            if (file != null) {
                Toast.makeText(activity, "日志已保存：${file.absolutePath}", Toast.LENGTH_LONG).show()
                AppLog.i(TAG, "manual log exported: ${file.absolutePath}")
            } else {
                Toast.makeText(activity, "暂无日志可保存", Toast.LENGTH_SHORT).show()
                AppLog.w(TAG, "manual log export skipped: empty buffer or write failed")
            }
        }
    }

    private fun uploadLogs(button: TextView) {
        if (uploadJob?.isActive == true) return
        uploadJob = activity.homeScope.launch {
            button.isEnabled = false
            button.text = "上传中…"
            val app = activity.applicationContext
            try {
                AppLog.i(TAG, "manual log upload requested")
                val lines = AppLog.collectCurrentLogs(app)
                if (lines.isEmpty()) {
                    Toast.makeText(activity, "暂无日志可上传", Toast.LENGTH_SHORT).show()
                    AppLog.w(TAG, "manual log upload skipped: empty logs")
                    return@launch
                }
                val packageInfo = app.packageManager.getPackageInfo(app.packageName, 0)
                val metadata = LogUploadClient.Metadata(
                    versionName = packageInfo.versionName ?: "unknown",
                    versionCode = packageInfo.longVersionCode,
                    vehicleModel = activity.settings.vehicle.first().resolve().id,
                    device = "${Build.MANUFACTURER} ${Build.MODEL} (SDK ${Build.VERSION.SDK_INT})",
                )
                val currentJob = requireNotNull(coroutineContext[Job])
                val client = LogUploadClient(currentJob)
                val handle = currentJob.invokeOnCompletion { client.disconnect() }
                val result = try {
                    withContext(Dispatchers.IO) { client.upload(lines, metadata) }
                } finally {
                    handle.dispose()
                }
                val kb = String.format(Locale.US, "%.1f KB", result.compressedBytes / 1024.0)
                AppLog.i(TAG, "manual log uploaded: id=${result.id} bytes=${result.compressedBytes} lines=${result.lineCount}")
                if (!activity.isFinishing && !activity.isDestroyed) {
                    val body = if (result.id.isNotBlank()) {
                        "日志编号：${result.id}\n压缩大小：$kb（${result.lineCount} 行）\n\n反馈问题时提供该编号即可定位日志。"
                    } else {
                        "上传成功（$kb，${result.lineCount} 行）。"
                    }
                    MaterialAlertDialogBuilder(activity)
                        .setTitle("日志已上传")
                        .setMessage(body)
                        .setPositiveButton("确定", null)
                        .show()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: IOException) {
                AppLog.w(TAG, "manual log upload failed: ${error.message}", error)
                if (!activity.isFinishing && !activity.isDestroyed) {
                    Toast.makeText(activity, "日志上传失败：${error.message ?: "网络异常"}", Toast.LENGTH_LONG).show()
                }
            } catch (error: RuntimeException) {
                AppLog.w(TAG, "manual log upload failed", error)
                if (!activity.isFinishing && !activity.isDestroyed) {
                    Toast.makeText(activity, "日志上传失败：${error.message ?: "未知错误"}", Toast.LENGTH_LONG).show()
                }
            } finally {
                button.isEnabled = true
                button.text = "上传"
            }
        }
    }

    private companion object {
        const val TAG = "SettingsActivity"
    }
}
