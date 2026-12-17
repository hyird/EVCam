package io.github.hyird.evcam.ui.settings

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.CheckedTextView
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.github.hyird.evcam.R
import io.github.hyird.evcam.domain.settings.AvoidanceBehaviors
import io.github.hyird.evcam.platform.settings.AvoidanceSettings

class AvoidanceSettingsSection(
    private val activity: SettingsActivity,
    private val cards: SettingsCardFactory,
) {
    fun create(): View {
        val row = cards.cardContainer()
        row.addView(cards.cardTexts(
            "泊车/全景避让",
            "设置立即生效。仅勾选“停止录制”时暂停，避让结束后按当前录制意愿恢复。",
            0,
            useWeight = false
        ))
        val settings = activity.settings
        val targets = AvoidanceSettings.defaultTargets.associateWith { target ->
            cards.styleCheckBox(CheckBox(activity).apply {
                text = target.label
                setOnClickListener { settings.setTarget(target, isChecked) }
            })
        }
        row.addView(labeledHorizontalOptionsRow("App/窗口") {
            targets.values.forEach { checkbox ->
                addView(checkbox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = cards.dp(26)
                })
            }
        })
        val exit = cards.settingSwitch(false) { settings.setBehavior(AvoidanceBehaviors.EXIT_FOREGROUND, it) }
        val stop = cards.settingSwitch(false) { settings.setBehavior(AvoidanceBehaviors.STOP_RECORDING, it) }
        val hide = cards.settingSwitch(false) { settings.setBehavior(AvoidanceBehaviors.HIDE_BLIND_SPOT, it) }
        row.addView(labeledHorizontalOptionsRow("避让行为") {
            addView(compactSwitch("退出前台", exit))
            addView(compactSwitch("停止录制", stop))
            addView(compactSwitch("补盲避让", hide))
        })
        activity.bind(settings.avoidance) { state ->
            targets.forEach { (target, checkbox) -> checkbox.isChecked = target.value in state.targets }
            exit.isChecked = state.exitForeground
            stop.isChecked = state.stopRecording
            hide.isChecked = state.hideBlindSpot
        }
        return row
    }

    private fun labeledHorizontalOptionsRow(label: String, buildOptions: LinearLayout.() -> Unit): View {
        val line = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, cards.dp(8), 0, 0)
        }
        line.addView(TextView(activity).apply {
            text = label
            textSize = 22f
            maxLines = 1
            includeFontPadding = false
            setTextColor(ContextCompat.getColor(activity, R.color.settings_title_primary))
        }, LinearLayout.LayoutParams(cards.dp(128), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = cards.dp(18)
        })
        val options = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            buildOptions()
        }
        line.addView(HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(options)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return line
    }

    private fun compactSwitch(label: String, switch: CheckedTextView): View {
        val option = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, cards.dp(12), 0)
        }
        option.addView(TextView(activity).apply {
            text = label
            textSize = 20f
            includeFontPadding = false
            setTextColor(ContextCompat.getColor(activity, R.color.settings_title_primary))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = cards.dp(12)
        })
        option.addView(switch)
        return option
    }
}
