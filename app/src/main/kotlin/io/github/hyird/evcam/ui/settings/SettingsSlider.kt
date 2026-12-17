package io.github.hyird.evcam.ui.settings

import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import io.github.hyird.evcam.R
import java.util.Locale
import kotlin.math.roundToInt

/** The thumb sends edits; only a rendered settings value updates the label or the input dialog. */
internal class SettingsSlider(
    private val activity: SettingsActivity,
    cards: SettingsCardFactory,
    private val label: String,
    private val min: Float,
    private val max: Float,
    private val integer: Boolean = false,
    editable: Boolean = true,
    private val onChange: (Float) -> Unit,
) : LinearLayout(activity) {
    private val text = TextView(activity)
    private val slider = cards.styleSlider(SeekBar(activity))
    private var rendered = Float.NaN
    private var display = ""
    private var dialog: AlertDialog? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, cards.dp(6), 0, cards.dp(6))
        text.textSize = 16f
        text.includeFontPadding = false
        text.setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        if (editable) text.setOnClickListener { edit() }
        addView(text, LayoutParams(cards.dp(if (integer) 110 else 104), WRAP_CONTENT).apply {
            marginEnd = cards.dp(if (integer) 10 else 14)
        })
        slider.max = if (integer) (max - min).toInt() else 1000
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val value = if (integer) min + progress else min + (max - min) * progress / slider.max
                val next = format(value)
                // AVM presets carry more precision than the slider. Do not round untouched values.
                if (next != display) onChange(next.toFloat())
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
        })
        addView(slider, LayoutParams(0, cards.dp(40), 1f))
    }

    fun render(value: Float) {
        if (value == rendered) return
        rendered = value
        dialog?.dismiss()
        dialog = null
        val bounded = value.coerceIn(min, max)
        display = format(bounded)
        text.text = if (integer) "$label  $display" else "$label $display"
        slider.progress = if (integer) (bounded - min).toInt() else ((bounded - min) / (max - min) * slider.max).roundToInt()
    }

    private fun format(value: Float) = if (integer) value.toInt().toString() else String.format(Locale.US, "%.2f", value)

    private fun edit() {
        val type = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
        dialog = activity.showInputDialog(
            title = label,
            value = display,
            inputType = if (integer) type else type or InputType.TYPE_NUMBER_FLAG_DECIMAL,
        ) { input ->
            val value = if (integer) {
                input.toIntOrNull()?.toFloat() ?: return@showInputDialog "请输入整数"
            } else {
                input.toFloatOrNull()?.takeIf { it.isFinite() } ?: return@showInputDialog "请输入有效数字"
            }
            onChange(format(value.coerceIn(min, max)).toFloat())
            null
        }
    }

    override fun onDetachedFromWindow() {
        dialog?.dismiss()
        dialog = null
        super.onDetachedFromWindow()
    }
}
