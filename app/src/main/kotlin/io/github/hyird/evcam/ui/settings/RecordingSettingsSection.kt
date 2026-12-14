package io.github.hyird.evcam.ui.settings

import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.github.hyird.evcam.R
import io.github.hyird.evcam.domain.camera.RecordingBitrate
import io.github.hyird.evcam.domain.settings.RecordingCodec
import io.github.hyird.evcam.domain.settings.SettingsCategory
import io.github.hyird.evcam.platform.settings.RecordingConfig
import io.github.hyird.evcam.platform.settings.RecordingSettings
import io.github.hyird.evcam.platform.settings.SettingsRepository
import io.github.hyird.evcam.service.CameraServiceCommands
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale

class RecordingSettingsSection(
    private val activity: SettingsActivity,
    private val cards: SettingsCardFactory,
) {
    private var loadJob: Job? = null

    fun bind(row: LinearLayout) {
        loadJob?.cancel()
        row.removeAllViews()
        val header = cards.cardTexts("录制设置", "正在读取摄像头分辨率…", 0, useWeight = false)
        row.addView(header)
        loadJob = activity.homeScope.launch {
            val available = RecordingSettings.loadResolutionOptions(activity.applicationContext)
            val config = SettingsRepository.recordingConfig(activity, available)
            val sizes = if (config.size in available) available else listOf(config.size) + available
            val summary = header.getChildAt(1) as TextView
            summary.text = summaryFor(config.size)
            bindControls(row, summary, sizes, config)
        }
    }

    private fun summaryFor(size: Size): String {
        fun minimum(hevc: Boolean): String {
            val bps = RecordingBitrate(size.width, size.height, hevc).minimum
            return String.format(Locale.US, "%.2f", bps / 1_000_000.0).trimEnd('0').trimEnd('.')
        }
        return "帧率和码率自动调整。目标码率下限：H.264 ${minimum(false)} Mbps，H.265 ${minimum(true)} Mbps。"
    }

    private fun bindControls(row: LinearLayout, summary: TextView, sizes: List<Size>, config: RecordingConfig) {
        val controls = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, cards.dp(12), 0, 0)
        }
        controls.addView(dropdownCell(
            label = "摄像头与录像分辨率",
            labels = sizes.map { "${it.width}×${it.height}" },
            selectedIndex = sizes.indexOf(config.size),
            onSelected = { index ->
                val size = sizes[index]
                RecordingSettings.setResolution(activity, size)
                summary.text = summaryFor(size)
                CameraServiceCommands.notifySettingsChanged(activity, SettingsCategory.RECORDING)
            },
        ))
        controls.addView(dropdownCell(
            label = "视频编码",
            labels = RecordingCodec.entries.map {
                when (it) {
                    RecordingCodec.AUTO -> "自动"
                    RecordingCodec.AVC -> "H.264"
                    RecordingCodec.HEVC -> "H.265"
                }
            },
            selectedIndex = RecordingCodec.entries.indexOf(config.codec),
            onSelected = { index ->
                RecordingSettings.setCodec(activity, RecordingCodec.entries[index])
                CameraServiceCommands.notifySettingsChanged(activity, SettingsCategory.RECORDING)
            },
        ))
        controls.addView(dropdownCell(
            label = "分段时长",
            labels = RecordingSettings.segmentMinuteOptions.map { "${it}分钟" },
            selectedIndex = RecordingSettings.segmentMinuteOptions.indexOf(config.segmentMinutes),
            onSelected = { index ->
                RecordingSettings.setSegmentMinutes(activity, RecordingSettings.segmentMinuteOptions[index])
                CameraServiceCommands.notifySettingsChanged(activity, SettingsCategory.RECORDING)
            },
        ))
        row.addView(controls)
        row.addView(TextView(activity).apply {
            text = "更改编码或分辨率会先保存当前片段。更改分辨率还会重连摄像头。分段时长从下一段生效。"
            textSize = 16f
            setPadding(0, cards.dp(12), 0, 0)
            setTextColor(ContextCompat.getColor(activity, R.color.settings_title_secondary))
        })
    }

    private fun dropdownCell(label: String, labels: List<String>, selectedIndex: Int, onSelected: (Int) -> Unit): View {
        val cell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            setPadding(cards.dp(4), 0, cards.dp(4), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        cell.addView(TextView(activity).apply {
            text = label
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val dropdown = cards.dropdownField(
            title = label,
            labels = labels,
            selectedIndex = selectedIndex,
            onSelected = onSelected,
        )
        cell.addView(dropdown, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = cards.dp(6) })
        cell.setOnClickListener { dropdown.performClick() }
        return cell
    }
}
