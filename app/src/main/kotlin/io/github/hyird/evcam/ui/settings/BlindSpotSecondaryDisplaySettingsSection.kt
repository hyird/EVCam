package io.github.hyird.evcam.ui.settings

import android.app.AlertDialog
import android.hardware.display.DisplayManager
import android.text.InputType
import android.util.Size
import android.view.Display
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
import io.github.hyird.evcam.domain.settings.SettingsCategory
import io.github.hyird.evcam.platform.settings.BlindSpotSettings
import io.github.hyird.evcam.service.CameraServiceCommands

internal class BlindSpotSecondaryDisplaySettingsSection(
    private val activity: SettingsActivity,
    private val cards: SettingsCardFactory,
) {
    private var displaySize = Size(1920, 1080)

    fun create(): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        card.addView(cards.cardTexts(
            title = "副屏补盲",
            subtitle = "补盲触发时在副屏指定位置同步显示补盲画面",
            useWeight = false,
        ))

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (BlindSpotSettings.isSecondaryDisplayEnabled(activity)) View.VISIBLE else View.GONE
        }
        card.addView(enableRow(container))
        if (container.visibility == View.VISIBLE) rebuildParams(container)
        card.addView(container)
        return card
    }

    private fun enableRow(paramsContainer: LinearLayout): View {
        val row = cards.switchRow()
        row.addView(TextView(activity).apply {
            text = "启用副屏补盲"
            textSize = 16f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val switch = cards.settingSwitch(BlindSpotSettings.isSecondaryDisplayEnabled(activity)) { enabled ->
            BlindSpotSettings.setSecondaryDisplayEnabled(activity, enabled)
            if (enabled) {
                if (BlindSpotSettings.secondaryDisplayId(activity) < 0) {
                    detectDisplays().firstOrNull()?.let { BlindSpotSettings.setSecondaryDisplayId(activity, it.id) }
                }
                rebuildParams(paramsContainer)
            }
            paramsContainer.visibility = if (enabled) View.VISIBLE else View.GONE
            notifyChanged()
        }
        row.addView(switch)
        return row
    }

    private fun rebuildParams(container: LinearLayout) {
        container.removeAllViews()

        val savedDisplayId = BlindSpotSettings.secondaryDisplayId(activity)
        updateDisplaySize(savedDisplayId)

        container.addView(displayIdRow(container))
        container.addView(rotationRow())
        container.addView(sliderRow("位置 X", 0, displaySize.width, BlindSpotSettings.secondaryDisplayX(activity)) { value ->
            saveBounds(x = value)
        })
        container.addView(sliderRow("位置 Y", 0, displaySize.height, BlindSpotSettings.secondaryDisplayY(activity)) { value ->
            saveBounds(y = value)
        })
        container.addView(sliderRow("宽度", 1, displaySize.width, BlindSpotSettings.secondaryDisplayWidth(activity)) { value ->
            saveBounds(width = value)
        })
        container.addView(sliderRow("高度", 1, displaySize.height, BlindSpotSettings.secondaryDisplayHeight(activity)) { value ->
            saveBounds(height = value)
        })
        container.addView(borderRow())
        container.addView(previewButton())
    }

    private fun displayIdRow(container: LinearLayout): View {
        val displays = detectDisplays()
        val savedId = BlindSpotSettings.secondaryDisplayId(activity)
        val selectedIndex = displays.indexOfFirst { it.id == savedId }

        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        row.addView(TextView(activity).apply {
            text = "副屏"
            textSize = 16f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        if (displays.isEmpty()) {
            row.addView(TextView(activity).apply {
                text = "未检测到副屏"
                textSize = 16f
                setTextColor(ContextCompat.getColor(activity, R.color.text_secondary))
            })
        } else {
            val labels = displays.mapTo(mutableListOf()) { it.label }
            if (selectedIndex < 0) labels.add("请选择副屏")
            val dropdown = cards.dropdownField(
                labels = labels,
                selectedIndex = if (selectedIndex < 0) labels.lastIndex else selectedIndex,
                onSelected = { position ->
                    BlindSpotSettings.setSecondaryDisplayId(activity, displays[position].id)
                    notifyChanged()
                    rebuildParams(container)
                },
                widthDp = 280,
            )
            row.addView(dropdown, LinearLayout.LayoutParams(dp(280), ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        return row
    }

    private fun rotationRow(): View {
        val labels = listOf("0°", "90°", "180°", "270°")
        val values = listOf(0, 90, 180, 270)
        val current = BlindSpotSettings.secondaryDisplayRotation(activity)
        val selected = values.indexOf(current).coerceAtLeast(0)

        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        row.addView(TextView(activity).apply {
            text = "旋转角度"
            textSize = 16f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val dropdown = cards.dropdownField(
            labels = labels,
            selectedIndex = selected,
            onSelected = { position ->
                BlindSpotSettings.setSecondaryDisplayRotation(activity, values[position])
                notifyChanged()
            },
            widthDp = 160,
        )
        row.addView(dropdown, LinearLayout.LayoutParams(dp(160), ViewGroup.LayoutParams.WRAP_CONTENT))
        return row
    }

    private fun sliderRow(label: String, min: Int, max: Int, value: Int, onChanged: (Int) -> Unit): View {
        val clampedMax = max.coerceAtLeast(min + 1)
        val clampedValue = value.coerceIn(min, clampedMax)
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val valueLabel = TextView(activity).apply {
            text = "$label  $clampedValue"
            textSize = 16f
            includeFontPadding = false
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }
        val seekBar = cards.styleSlider(SeekBar(activity).apply {
            this.max = clampedMax - min
            progress = clampedValue - min
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val current = progress + min
                    valueLabel.text = "$label  $current"
                    onChanged(current)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            })
        })
        valueLabel.setOnClickListener {
            val input = EditText(activity).apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
                setText((seekBar.progress + min).toString())
                selectAll()
            }
            AlertDialog.Builder(activity)
                .setTitle(label)
                .setView(input)
                .setPositiveButton("确定") { _, _ ->
                    val v = input.text.toString().toIntOrNull() ?: return@setPositiveButton
                    val clamped = v.coerceIn(min, clampedMax)
                    seekBar.progress = clamped - min
                    valueLabel.text = "$label  $clamped"
                    onChanged(clamped)
                }
                .setNegativeButton("取消", null)
                .show()
        }
        row.addView(valueLabel, LinearLayout.LayoutParams(dp(110), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(10)
        })
        row.addView(seekBar, LinearLayout.LayoutParams(0, dp(40), 1f))
        return row
    }

    private fun borderRow(): View {
        val row = cards.switchRow()
        row.addView(TextView(activity).apply {
            text = "白色边框"
            textSize = 16f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val switch = cards.settingSwitch(BlindSpotSettings.isSecondaryDisplayBorderEnabled(activity)) { enabled ->
            BlindSpotSettings.setSecondaryDisplayBorderEnabled(activity, enabled)
            notifyChanged()
        }
        row.addView(switch)
        return row
    }

    private fun previewButton(): View = cards.actionButton("预览副屏补盲", {
        CameraServiceCommands.showBlindSpotPreview(activity, "left")
        Toast.makeText(activity, "已触发补盲预览", Toast.LENGTH_SHORT).show()
    }, minWidthDp = 220, minHeightDp = 80).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(80)).apply {
            setMargins(0, dp(8), 0, dp(8))
        }
    }

    private data class DisplayInfo(val id: Int, val label: String)

    private fun detectDisplays(): List<DisplayInfo> {
        val dm = activity.getSystemService(DisplayManager::class.java) ?: return emptyList()
        return dm.displays
            .filter { it.displayId != Display.DEFAULT_DISPLAY }
            .map { display ->
                val size = displayRealSize(display)
                DisplayInfo(
                    id = display.displayId,
                    label = "副屏 ${display.displayId}（${size.width}×${size.height}）",
                )
            }
    }

    private fun updateDisplaySize(displayId: Int) {
        val dm = activity.getSystemService(DisplayManager::class.java) ?: return
        val display = dm.getDisplay(displayId) ?: return
        displaySize = displayRealSize(display)
    }

    @Suppress("DEPRECATION")
    private fun displayRealSize(display: Display): Size {
        val metrics = android.util.DisplayMetrics()
        display.getRealMetrics(metrics)
        return Size(metrics.widthPixels, metrics.heightPixels)
    }

    private fun saveBounds(
        x: Int = BlindSpotSettings.secondaryDisplayX(activity),
        y: Int = BlindSpotSettings.secondaryDisplayY(activity),
        width: Int = BlindSpotSettings.secondaryDisplayWidth(activity),
        height: Int = BlindSpotSettings.secondaryDisplayHeight(activity),
    ) {
        BlindSpotSettings.setSecondaryDisplayBounds(activity, x, y, width, height)
        notifyChanged()
    }

    private fun notifyChanged() {
        CameraServiceCommands.notifySettingsChanged(activity, SettingsCategory.BLIND_SPOT)
    }

    private fun dp(value: Int): Int = cards.dp(value)
}
