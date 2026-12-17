package io.github.hyird.evcam.ui.settings

import android.view.Gravity
import android.view.View
import android.widget.CheckedTextView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import io.github.hyird.evcam.R
import io.github.hyird.evcam.domain.camera.CameraCommand.Side
import io.github.hyird.evcam.domain.settings.SettingsSnapshot.SecondaryDisplay

internal class BlindSpotSecondaryDisplaySettingsSection(
    private val activity: SettingsActivity,
    private val cards: SettingsCardFactory,
) {
    private val settings = activity.settings.secondary

    fun create(): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, cards.dp(12), 0, 0)
        }
        card.addView(cards.cardTexts(
            title = "副屏补盲",
            subtitle = "补盲触发时在副屏指定位置同步显示补盲画面",
            useWeight = false,
        ))
        var rendered: SecondaryDisplayState? = null
        val toggle = cards.addToggle(card, "启用副屏补盲") { enabled ->
            rendered?.let { settings.setEnabled(it, enabled) }
        }
        toggle.isEnabled = false
        var controls: Controls? = null
        activity.bind(settings.state) { state ->
            val previous = rendered
            rendered = state
            toggle.isEnabled = true
            toggle.isChecked = state.config.enabled
            if (previous == null || previous.devices != state.devices || previous.config.displayId != state.config.displayId) {
                controls?.let { card.removeView(it) }
                controls = null
            }
            if (state.config.enabled) {
                if (controls == null) controls = Controls(state).also { card.addView(it) }
                controls?.render(state.config)
            }
            controls?.isVisible = state.config.enabled
        }
        return card
    }

    private inner class Controls(state: SecondaryDisplayState) : LinearLayout(activity) {
        private val rotations = listOf(0, 90, 180, 270)
        private val rotationField: SettingsCardFactory.DropdownFieldView
        private val sliders: List<SettingsSlider>
        private val border: CheckedTextView

        init {
            orientation = VERTICAL
            val displayRow = labeledRow("副屏")
            if (state.devices.isEmpty()) {
                displayRow.addView(TextView(activity).apply {
                    text = "未检测到副屏"
                    textSize = 16f
                    setTextColor(ContextCompat.getColor(activity, R.color.text_secondary))
                })
            } else {
                val labels = state.devices.mapTo(mutableListOf()) { "副屏 ${it.id}（${it.width}×${it.height}）" }
                if (state.selected == null) labels.add("请选择副屏")
                displayRow.addView(cards.dropdownField(
                    title = "副屏",
                    labels = labels,
                    selectedIndex = state.selected?.let { state.devices.indexOf(it) } ?: labels.lastIndex,
                    onSelected = { position -> settings.setDisplay(state.devices[position].id) },
                    widthDp = 280,
                ))
            }
            addView(displayRow)
            rotationField = cards.dropdownField(
                title = "旋转角度",
                labels = rotations.map { "$it°" },
                selectedIndex = 0,
                onSelected = { position -> settings.rotate(rotations[position]) },
                widthDp = 160,
            )
            addView(labeledRow("旋转角度").apply { addView(rotationField) })
            sliders = DisplayField.entries.map { field ->
                SettingsSlider(activity, cards, field.label, field.min.toFloat(), field.max(state).toFloat(), integer = true) {
                    settings.adjust(state, field, it.toInt())
                }.also { addView(it) }
            }
            border = cards.addToggle(this, "白色边框", settings::setBorder)
            addView(cards.parameterButton("预览副屏补盲") {
                activity.previewBlindSpot(Side.LEFT)
                Toast.makeText(activity, "已触发补盲预览", Toast.LENGTH_SHORT).show()
            })
        }

        fun render(config: SecondaryDisplay) {
            rotationField.select(rotations.indexOf(config.rotation).coerceAtLeast(0))
            DisplayField.entries.forEach { field -> sliders[field.ordinal].render(field.read(config).toFloat()) }
            border.isChecked = config.showBorder
        }

        private fun labeledRow(label: String) = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, cards.dp(8), 0, cards.dp(8))
            addView(cards.parameterLabel(label))
        }
    }
}
