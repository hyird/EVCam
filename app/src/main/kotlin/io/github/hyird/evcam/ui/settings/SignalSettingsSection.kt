package io.github.hyird.evcam.ui.settings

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
import androidx.core.view.isVisible
import io.github.hyird.evcam.R
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive

class SignalSettingsSection(
    private val activity: SettingsActivity,
    private val cards: SettingsCardFactory,
) {
    private val settings = activity.settings

    fun blindSpotCard(): View = propIdSwitchCard(
        title = "转向补盲",
        subtitle = "监听 VHAL 转向灯属性；左=${SettingsSnapshot.LEFT_TURN_VALUE} 右=${SettingsSnapshot.RIGHT_TURN_VALUE} 关=${SettingsSnapshot.OFF_TURN_VALUE}；归零后按设定延迟关闭补盲窗口",
        state = settings.turnSignal,
        defaultPropId = SettingsSnapshot.DEFAULT_TURN_SIGNAL_PROP_ID,
        invalidToast = "转向灯属性ID无效",
        successToast = "补盲设置已生效",
        writer = settings::setTurnSignal,
    ) {
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(hideDelayRow())
            addView(FisheyeSettingsSection(activity, cards).createBlindSpot())
            addView(BlindSpotCorrectionSettingsSection(activity, cards).create())
            addView(BlindSpotSecondaryDisplaySettingsSection(activity, cards).create())
        }
    }

    fun customKeyCard(): View = propIdSwitchCard(
        title = "定制键调出/隐藏",
        subtitle = "监听 VHAL 按钮属性值变为 4 时切换主界面显示状态",
        state = settings.customKey,
        defaultPropId = SettingsSnapshot.DEFAULT_BUTTON_PROP_ID,
        invalidToast = "属性ID无效",
        successToast = "定制键设置已生效",
        writer = settings::setCustomKey,
    )

    private fun propIdSwitchCard(
        title: String,
        subtitle: String,
        state: Flow<Signal>,
        defaultPropId: Int,
        invalidToast: String,
        successToast: String,
        writer: (Boolean, Int) -> Unit,
        extraContent: (() -> View)? = null,
    ): View {
        val row = cards.cardContainer()
        row.addView(cards.cardTexts(title, subtitle, useWeight = false))
        val propEdit = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
            setSingleLine(true)
            textSize = 16f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(activity, R.color.text_secondary))
            hint = defaultPropId.toString()
            setBackgroundResource(R.drawable.settings_field_bg)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val scope = activity.homeScope
        var rendered: Signal? = null
        fun save(toggle: Boolean? = null, showToast: Boolean) {
            val current = rendered ?: return
            if (!scope.isActive) return
            val id = propEdit.text.toString().trim().toIntOrNull()
            if (id == null || id <= 0) {
                Toast.makeText(activity, invalidToast, Toast.LENGTH_SHORT).show()
                propEdit.setText(current.propId.toString())
                return
            }
            if (toggle != null || current.propId != id) writer(toggle ?: current.enabled, id)
            if (showToast) Toast.makeText(activity, successToast, Toast.LENGTH_SHORT).show()
        }
        val switch = cards.settingSwitch(false) { save(toggle = it, showToast = true) }
        val controls = LinearLayout(activity).apply { gravity = Gravity.CENTER }
        controls.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        controls.addView(propEdit, LinearLayout.LayoutParams(dp(150), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(12) })
        controls.addView(switch)
        row.addView(controls)
        propEdit.setOnEditorActionListener { _, _, _ -> save(showToast = true); true }
        propEdit.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) save(showToast = false) }
        var extras: View? = null
        activity.bind(state) { next ->
            if (rendered?.propId != next.propId) propEdit.setText(next.propId.toString())
            rendered = next
            switch.isChecked = next.enabled
            if (next.enabled && extras == null) extras = extraContent?.invoke()?.also { row.addView(it) }
            extras?.isVisible = next.enabled
        }
        return row
    }

    private fun hideDelayRow(): View {
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        val label = TextView(activity).apply {
            textSize = 16f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }
        container.addView(label)
        val minDelay = SettingsSnapshot.MIN_HIDE_DELAY_SECONDS
        val maxDelay = SettingsSnapshot.MAX_HIDE_DELAY_SECONDS
        val slider = cards.styleSlider(SeekBar(activity).apply {
            max = maxDelay - minDelay
            setPadding(0, dp(8), 0, dp(8))
        })
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) settings.setHideDelay(progress + minDelay)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
        })
        label.setOnClickListener {
            activity.showInputDialog("关闭延迟（秒）", (slider.progress + minDelay).toString()) { text ->
                val value = text.toIntOrNull() ?: return@showInputDialog "请输入整数"
                settings.setHideDelay(value)
                null
            }
        }
        activity.bind(settings.hideDelay) { seconds ->
            label.text = "关闭延迟：${seconds} 秒"
            slider.progress = seconds - minDelay
        }
        container.addView(slider, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        return container
    }

    private fun dp(value: Int): Int = cards.dp(value)
}
