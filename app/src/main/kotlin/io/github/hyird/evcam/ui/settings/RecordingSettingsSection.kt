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
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import java.util.Locale

class RecordingSettingsSection(
    private val activity: SettingsActivity,
    private val cards: SettingsCardFactory,
) {
    private val settings = activity.settings

    fun create(): View {
        val row = cards.cardContainer()
        val loading = "正在读取摄像头分辨率…"
        val header = cards.cardTexts("录制设置", loading, 0, useWeight = false)
        row.addView(header)
        val controls = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, cards.dp(12), 0, 0)
        }
        row.addView(controls)
        val note = TextView(activity).apply {
            text = "更改编码或分辨率会先保存当前片段。更改分辨率还会重连摄像头。分段时长从下一段生效。"
            textSize = 16f
            setPadding(0, cards.dp(12), 0, 0)
            setTextColor(ContextCompat.getColor(activity, R.color.settings_title_secondary))
        }
        row.addView(note)
        var previous: RecordingOptions? = null
        lateinit var resolution: SettingsCardFactory.DropdownFieldView
        lateinit var codec: SettingsCardFactory.DropdownFieldView
        lateinit var duration: SettingsCardFactory.DropdownFieldView
        activity.bind(settings.recording) { options ->
            val old = previous
            previous = options
            controls.visibility = if (options == null) View.GONE else View.VISIBLE
            note.visibility = controls.visibility
            if (options == null) {
                header.subtitleView.text = loading
                controls.removeAllViews()
                return@bind
            }
            val (config, sizes) = options
            if (old?.config?.size != config.size) header.subtitleView.text = summaryFor(config.size)
            val minutes = SettingsSnapshot.segmentMinuteOptions
            if (old?.sizes != sizes) {
                controls.removeAllViews()
                resolution = controls.dropdownCell("摄像头与录像分辨率", sizes.map { "${it.width}×${it.height}" }) {
                    settings.setResolution(sizes[it])
                }
                codec = controls.dropdownCell("视频编码", RecordingCodec.entries.map {
                    when (it) {
                        RecordingCodec.AUTO -> "自动"
                        RecordingCodec.AVC -> "H.264"
                        RecordingCodec.HEVC -> "H.265"
                    }
                }) { settings.setCodec(RecordingCodec.entries[it]) }
                duration = controls.dropdownCell("分段时长", minutes.map { "${it}分钟" }) {
                    settings.setSegmentMinutes(minutes[it])
                }
            }
            resolution.select(sizes.indexOf(config.size))
            codec.select(config.codec.ordinal)
            duration.select(minutes.indexOf(config.segmentMinutes))
        }
        return row
    }

    private fun summaryFor(size: Size): String {
        val budget = RecordingBitrate(size.width, size.height)
        fun mbps(bps: Int) = String.format(Locale.US, "%.2f", bps / 1_000_000.0).trimEnd('0').trimEnd('.')
        return "单路预算 ${mbps(budget.singleCamera)} Mbps，四路合成上限 ${mbps(budget.maximum)} Mbps。" +
            "目标码率随负载自动调整，最低 ${mbps(budget.minimum)} Mbps，最高受编码器限制。"
    }

    private fun LinearLayout.dropdownCell(
        label: String,
        labels: List<String>,
        onSelected: (Int) -> Unit,
    ): SettingsCardFactory.DropdownFieldView {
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
            selectedIndex = 0,
            onSelected = onSelected,
        )
        cell.addView(dropdown, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = cards.dp(6) })
        cell.setOnClickListener { dropdown.performClick() }
        addView(cell)
        return dropdown
    }
}
