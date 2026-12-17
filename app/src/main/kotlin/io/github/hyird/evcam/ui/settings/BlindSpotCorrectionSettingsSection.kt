package io.github.hyird.evcam.ui.settings

import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.view.isVisible
import io.github.hyird.evcam.domain.camera.CameraCommand.Side
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.domain.settings.SettingsSnapshot

internal class BlindSpotCorrectionSettingsSection(
    private val activity: SettingsActivity,
    private val cards: SettingsCardFactory,
) {
    private val settings = activity.settings

    fun create(): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, cards.dp(12), 0, 0)
        }
        card.addView(cards.cardTexts(
            title = "补盲画面矫正",
            subtitle = "左右摄像头可独立缩放、平移、旋转和镜像。调整后，小窗、悬浮窗和副屏从下一帧起同步生效。",
            useWeight = false,
        ))
        val window = windowModeRow(card)
        val toggle = cards.addToggle(card, "启用画面矫正", settings::setCorrectionEnabled)
        val params = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        card.addView(params)
        val left by lazy(LazyThreadSafetyMode.NONE) {
            params.addView(cards.parameterButton("恢复默认参数") {
                settings.resetCorrection()
                toast("补盲矫正参数已恢复默认")
            })
            SideRow(Side.LEFT, "左侧摄像头").also { params.addView(it) }
        }
        val right by lazy(LazyThreadSafetyMode.NONE) {
            SideRow(Side.RIGHT, "右侧摄像头").also { params.addView(it) }
        }
        activity.bind(settings.correction) { state ->
            window.select(if (state.windowMode == SettingsSnapshot.WINDOW_MODE_FLOATING_OVERLAY) 1 else 0)
            toggle.isChecked = state.enabled
            params.isVisible = state.enabled
            if (state.enabled) {
                left.render(state.left)
                right.render(state.right)
            }
        }
        return card
    }

    private fun windowModeRow(parent: LinearLayout): SettingsCardFactory.DropdownFieldView {
        val labels = listOf("系统小窗", "悬浮窗")
        val row = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            setPadding(0, cards.dp(8), 0, cards.dp(8))
        }
        row.addView(cards.parameterLabel("窗口类型"))
        val dropdown = cards.dropdownField(
            title = "窗口类型",
            labels = labels,
            selectedIndex = 0,
            canSelect = { position ->
                val allowed = position != 1 || Settings.canDrawOverlays(activity)
                if (!allowed) toast("请先授予悬浮窗权限")
                allowed
            },
            onSelected = { position ->
                settings.setWindowMode(if (position == 1) {
                    SettingsSnapshot.WINDOW_MODE_FLOATING_OVERLAY
                } else {
                    SettingsSnapshot.WINDOW_MODE_SYSTEM_SMALL_WINDOW
                })
                toast("补盲窗口已切换为${labels[position]}")
            },
            widthDp = 240,
        )
        row.addView(dropdown)
        row.setOnClickListener { dropdown.performClick() }
        parent.addView(row)
        return dropdown
    }

    private inner class SideRow(side: Side, title: String) : LinearLayout(activity) {
        init {
            orientation = VERTICAL
            setPadding(0, cards.dp(8), 0, cards.dp(4))
            cards.addCameraHeader(this, onReset = {
                settings.resetCorrection(side)
                toast("${title}矫正参数已恢复默认")
            }, onPreview = { activity.previewBlindSpot(side) }).text = title
        }

        private val sliders = CorrectionField.entries.map { field ->
            SettingsSlider(activity, cards, field.label, field.min, field.max) { value ->
                settings.adjust(side, field, value)
            }.also { addView(it) }
        }
        private val mirrorH = cards.addToggle(this, "水平镜像") { settings.mirror(side, horizontal = true, enabled = it) }
        private val mirrorV = cards.addToggle(this, "垂直镜像") { settings.mirror(side, horizontal = false, enabled = it) }
        private var previous: BlindSpotCorrection? = null

        fun render(value: BlindSpotCorrection) {
            if (value == previous) return
            previous = value
            CorrectionField.entries.forEach { field -> sliders[field.ordinal].render(field.read(value)) }
            mirrorH.isChecked = value.mirrorH
            mirrorV.isChecked = value.mirrorV
        }
    }

    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
}
