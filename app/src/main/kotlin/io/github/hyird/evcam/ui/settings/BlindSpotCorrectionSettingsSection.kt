package io.github.hyird.evcam.ui.settings

import android.app.AlertDialog
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import io.github.hyird.evcam.R
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.domain.settings.SettingsCategory
import io.github.hyird.evcam.platform.settings.BlindSpotSettings
import io.github.hyird.evcam.service.CameraServiceCommands
import java.util.Locale

internal class BlindSpotCorrectionSettingsSection(
    private val activity: SettingsActivity,
    private val cards: SettingsCardFactory,
) {
    fun create(): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        card.addView(cards.cardTexts(
            title = "补盲画面矫正",
            subtitle = "左右摄像头可独立缩放、平移、旋转和镜像。调整后，小窗、悬浮窗和副屏从下一帧起同步生效。",
            useWeight = false
        ))
        val paramsContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (BlindSpotSettings.isCorrectionEnabled(activity)) View.VISIBLE else View.GONE
        }
        fun rebuildParams() {
            paramsContainer.removeAllViews()
            paramsContainer.addView(resetButton { rebuildParams() })
            paramsContainer.addView(sideSection("left", "左侧摄像头"))
            paramsContainer.addView(sideSection("right", "右侧摄像头"))
        }
        card.addView(windowModeRow())
        card.addView(enableRow(paramsContainer))
        card.addView(paramsContainer)
        rebuildParams()
        return card
    }

    private fun windowModeRow(): View {
        val labels = listOf("系统小窗", "悬浮窗")
        val selected = if (BlindSpotSettings.windowMode(activity) == BlindSpotSettings.WINDOW_MODE_FLOATING_OVERLAY) 1 else 0
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setPadding(0, dp(8), 0, dp(8))
        }
        row.addView(TextView(activity).apply {
            text = "窗口类型"
            textSize = 16f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val dropdown = cards.dropdownField(
            labels = labels,
            selectedIndex = selected,
            canSelect = { position ->
                val allowed = position != 1 || Settings.canDrawOverlays(activity)
                if (!allowed) Toast.makeText(activity, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
                allowed
            },
            onSelected = { position ->
                val mode = if (position == 1) {
                    BlindSpotSettings.WINDOW_MODE_FLOATING_OVERLAY
                } else {
                    BlindSpotSettings.WINDOW_MODE_SYSTEM_SMALL_WINDOW
                }
                BlindSpotSettings.setWindowMode(activity, mode)
                CameraServiceCommands.notifySettingsChanged(activity, SettingsCategory.BLIND_SPOT)
                Toast.makeText(activity, "补盲窗口已切换为${labels[position]}", Toast.LENGTH_SHORT).show()
            },
            widthDp = 240,
        )
        row.addView(dropdown, LinearLayout.LayoutParams(dp(240), ViewGroup.LayoutParams.WRAP_CONTENT))
        row.setOnClickListener { dropdown.performClick() }
        return row
    }

    private fun enableRow(paramsContainer: View): View {
        val enableRow = cards.switchRow()
        enableRow.addView(TextView(activity).apply {
            text = "启用画面矫正"
            textSize = 16f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val enableSwitch = cards.settingSwitch(BlindSpotSettings.isCorrectionEnabled(activity)) { enabled ->
            BlindSpotSettings.setCorrectionEnabled(activity, enabled)
            paramsContainer.visibility = if (enabled) View.VISIBLE else View.GONE
            CameraServiceCommands.notifySettingsChanged(activity, SettingsCategory.BLIND_SPOT)
        }
        enableRow.addView(enableSwitch)
        return enableRow
    }

    private fun resetButton(onReset: () -> Unit): View = cards.actionButton("恢复默认参数", {
        BlindSpotSettings.resetAllCorrections(activity)
        CameraServiceCommands.notifySettingsChanged(activity, SettingsCategory.BLIND_SPOT)
        Toast.makeText(activity, "补盲矫正参数已恢复默认", Toast.LENGTH_SHORT).show()
        onReset()
    }, minWidthDp = 220, minHeightDp = 80).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(80)).apply {
            setMargins(0, dp(8), 0, dp(8))
        }
    }

    private fun sideSection(side: String, title: String): View {
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        val titleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(activity).apply {
            text = title
            textSize = 16f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        titleRow.addView(cards.actionButton("预览", {
            CameraServiceCommands.showBlindSpotPreview(activity, side)
        }, minWidthDp = 96, minHeightDp = 64), LinearLayout.LayoutParams(dp(96), dp(64)))
        container.addView(titleRow)

        var current = BlindSpotSettings.correction(activity, side)
        fun save(next: BlindSpotCorrection) {
            if (next == current) return
            current = next
            BlindSpotSettings.setCorrection(activity, side, next)
            CameraServiceCommands.notifySettingsChanged(activity, SettingsCategory.BLIND_SPOT)
        }
        container.addView(sliderRow(
            "缩放X",
            BlindSpotSettings.MIN_CORRECTION_SCALE,
            BlindSpotSettings.MAX_CORRECTION_SCALE,
            current.scaleX,
        ) { save(current.copy(scaleX = it)) })
        container.addView(sliderRow(
            "缩放Y",
            BlindSpotSettings.MIN_CORRECTION_SCALE,
            BlindSpotSettings.MAX_CORRECTION_SCALE,
            current.scaleY,
        ) { save(current.copy(scaleY = it)) })
        container.addView(sliderRow(
            "平移X",
            BlindSpotSettings.MIN_CORRECTION_TRANSLATE,
            BlindSpotSettings.MAX_CORRECTION_TRANSLATE,
            current.translateX,
        ) { save(current.copy(translateX = it)) })
        container.addView(sliderRow(
            "平移Y",
            BlindSpotSettings.MIN_CORRECTION_TRANSLATE,
            BlindSpotSettings.MAX_CORRECTION_TRANSLATE,
            current.translateY,
        ) { save(current.copy(translateY = it)) })
        container.addView(sliderRow(
            "旋转",
            BlindSpotSettings.MIN_CORRECTION_ROTATION,
            BlindSpotSettings.MAX_CORRECTION_ROTATION,
            current.rotation,
        ) { save(current.copy(rotation = it)) })
        container.addView(mirrorRow("水平镜像", current.mirrorH) { save(current.copy(mirrorH = it)) })
        container.addView(mirrorRow("垂直镜像", current.mirrorV) { save(current.copy(mirrorV = it)) })
        return container
    }

    private fun mirrorRow(label: String, checked: Boolean, onChanged: (Boolean) -> Unit): View {
        val line = cards.switchRow()
        line.addView(TextView(activity).apply {
            text = label
            textSize = 16f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val toggle = cards.settingSwitch(checked) { enabled -> onChanged(enabled) }
        line.addView(toggle)
        return line
    }

    private fun sliderRow(label: String, min: Float, rangeMax: Float, value: Float, onChanged: (Float) -> Unit): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        var currentValue = formatParam(value)
        val valueText = TextView(activity).apply {
            text = "$label $currentValue"
            textSize = 16f
            includeFontPadding = false
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }
        val seekBar = cards.styleSlider(SeekBar(activity).apply {
            max = 1000
            progress = (((value - min) / (rangeMax - min)) * max).toInt().coerceIn(0, max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val next = formatParam(min + (rangeMax - min) * progress / 1000f)
                    if (next == currentValue) return
                    currentValue = next
                    valueText.text = "$label $currentValue"
                    onChanged(next.toFloat())
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        })
        valueText.setOnClickListener {
            val input = EditText(activity).apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                setText(currentValue)
                selectAll()
            }
            AlertDialog.Builder(activity)
                .setTitle(label)
                .setView(input)
                .setPositiveButton("确定") { _, _ ->
                    val v = input.text.toString().toFloatOrNull() ?: return@setPositiveButton
                    val clamped = v.coerceIn(min, rangeMax)
                    currentValue = formatParam(clamped)
                    val formatted = currentValue.toFloat()
                    seekBar.progress = (((formatted - min) / (rangeMax - min)) * 1000).toInt().coerceIn(0, 1000)
                    valueText.text = "$label $currentValue"
                    onChanged(formatted)
                }
                .setNegativeButton("取消", null)
                .show()
        }
        row.addView(valueText, LinearLayout.LayoutParams(dp(104), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = dp(14)
        })
        row.addView(seekBar, LinearLayout.LayoutParams(0, dp(40), 1f))
        return row
    }

    private fun formatParam(value: Float): String = String.format(Locale.US, "%.2f", value)

    private fun dp(value: Int): Int = cards.dp(value)
}
