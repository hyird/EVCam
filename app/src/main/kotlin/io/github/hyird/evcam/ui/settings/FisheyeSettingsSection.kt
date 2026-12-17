package io.github.hyird.evcam.ui.settings

import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.view.isVisible
import io.github.hyird.evcam.domain.settings.FisheyeParams

class FisheyeSettingsSection(
    private val activity: SettingsActivity,
    private val cards: SettingsCardFactory,
) {
    fun create(): View = build(activity.settings.previewLenses)

    fun createBlindSpot(): View = build(activity.settings.blindSpotLenses)

    private fun build(controller: FisheyeSettingsController): View {
        val preview = controller.group == LensGroup.PREVIEW
        val group = if (preview) "预览/录制" else "补盲"
        val card = if (preview) cards.cardContainer() else LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, cards.dp(12), 0, 0)
        }
        card.addView(cards.cardTitle(if (preview) "鱼眼矫正" else "补盲鱼眼矫正"))
        val toggle = cards.addToggle(card, "启用${group}鱼眼矫正") { enabled ->
            controller.setEnabled(enabled)
            toast("${group}鱼眼已${if (enabled) "开启" else "关闭"}")
        }
        val params = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        card.addView(params)
        val lenses by lazy(LazyThreadSafetyMode.NONE) {
            params.addView(cards.parameterButton("导入$group AVM 960 内参") {
                controller.importAvm960()
                toast("$group AVM 960 内参已导入")
            })
            params.addView(cards.parameterButton(if (preview) "恢复预览/录制默认参数" else "恢复补盲鱼眼默认参数") {
                controller.resetAll()
                toast("${group}鱼眼参数已恢复默认")
            })
            controller.group.indices.map { index -> LensRow(controller, index).also { params.addView(it) } }
        }
        activity.bind(controller.state) { state ->
            toggle.isChecked = state.enabled
            params.isVisible = state.enabled
            if (state.enabled) lenses.forEach { it.render(state.lenses[it.index]) }
        }
        return card
    }

    private inner class LensRow(controller: FisheyeSettingsController, val index: Int) : LinearLayout(activity) {
        init {
            orientation = VERTICAL
            setPadding(0, cards.dp(8), 0, cards.dp(4))
        }

        private val title = cards.addCameraHeader(this, onReset = {
            controller.reset(index)
            toast("鱼眼参数已恢复默认")
        }, onPreview = {
            val side = controller.group.side(index)
            if (side == null) activity.previewCamera(index) else activity.previewBlindSpot(side)
        })
        private val sliders = LensField.entries.map { field ->
            SettingsSlider(activity, cards, field.label, field.min, field.max, editable = false) { value ->
                controller.adjust(index, field, value)
            }.also { addView(it) }
        }
        private var previous: FisheyeParams? = null

        fun render(params: FisheyeParams) {
            if (previous == params) return
            if (previous?.label != params.label) title.text = "${params.label} 摄像头"
            previous = params
            LensField.entries.forEach { field -> sliders[field.ordinal].render(field.read(params)) }
        }
    }

    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
}
