package io.github.hyird.evcam.ui.settings

import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.CheckedTextView
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.hyird.evcam.R

class SettingsCardFactory(private val activity: SettingsActivity) {
    fun cardContainer(bottomMarginDp: Int = 16): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(32), dp(28), dp(32), dp(28))
        background = ContextCompat.getDrawable(activity, R.drawable.settings_card_bg)
        minimumHeight = dp(128)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(bottomMarginDp.coerceAtLeast(12))
        }
    }

    fun cardTexts(
        title: String,
        subtitle: String,
        subtitleEndPaddingDp: Int = 12,
        useWeight: Boolean = true
    ): CardTexts = CardTexts(title, subtitle, subtitleEndPaddingDp).apply {
        layoutParams = if (useWeight) {
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        } else {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    inner class CardTexts internal constructor(
        title: String,
        subtitle: String,
        endPadding: Int,
    ) : LinearLayout(activity) {
        val subtitleView = cardSubtitle(subtitle)

        init {
            orientation = VERTICAL
            addView(cardTitle(title))
            subtitleView.setPadding(0, dp(8), dp(endPadding), 0)
            addView(subtitleView)
        }
    }

    fun cardTitle(title: String) = TextView(activity).apply {
        text = title
        setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.settings_title_size))
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        includeFontPadding = false
        setTextColor(ContextCompat.getColor(activity, R.color.settings_title_primary))
    }

    fun cardSubtitle(subtitle: String) = TextView(activity).apply {
        text = subtitle
        setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.settings_body_size))
        includeFontPadding = false
        setLineSpacing(dp(3).toFloat(), 1f)
        setTextColor(ContextCompat.getColor(activity, R.color.settings_title_secondary))
    }

    fun cardRow(bottomMarginDp: Int = 16, onClick: (() -> Unit)? = null): LinearLayout =
        LinearLayout(activity).apply { styleRow(bottomMarginDp, onClick) }

    private fun LinearLayout.styleRow(bottomMarginDp: Int = 16, onClick: (() -> Unit)? = null) {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(32), dp(24), dp(32), dp(24))
        background = ContextCompat.getDrawable(activity, R.drawable.settings_card_bg)
        minimumHeight = dp(128)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(bottomMarginDp)
        }
        if (onClick != null) {
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    fun switchRow(enabled: Boolean = true, onClick: (() -> Unit)? = null): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(6), 0, dp(6))
        isClickable = enabled && onClick != null
        isFocusable = enabled && onClick != null
        if (onClick != null) setOnClickListener { if (enabled) onClick() }
    }

    fun entryCard(title: String, subtitle: String, buttonText: String?, onClick: (() -> Unit)?): View {
        val row = cardRow(onClick = onClick)
        row.addView(cardTexts(title, subtitle, 0))
        if (buttonText != null && onClick != null) {
            row.addView(actionButton(buttonText, onClick))
        }
        return row
    }

    fun actionButton(
        text: String,
        onClick: (() -> Unit)? = null,
        minWidthDp: Int = 176,
        minHeightDp: Int? = null,
    ): TextView = TextView(activity).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.settings_action_size))
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        includeFontPadding = false
        minWidth = dp(minWidthDp)
        minHeight = minHeightDp?.let(::dp) ?: resources.getDimensionPixelSize(R.dimen.settings_action_height)
        setPadding(dp(24), dp(14), dp(24), dp(14))
        setTextColor(activity.getColorStateList(R.color.settings_action_text))
        background = ContextCompat.getDrawable(activity, R.drawable.settings_action_bg)
        isClickable = true
        isFocusable = true
        if (onClick != null) setOnClickListener { onClick() }
    }

    fun backButton(onClick: () -> Unit): TextView = TextView(activity).apply {
        text = "←"
        setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.settings_title_size))
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        includeFontPadding = false
        minWidth = dp(72)
        minHeight = dp(72)
        setTextColor(ContextCompat.getColor(activity, R.color.settings_button_text))
        background = ContextCompat.getDrawable(activity, R.drawable.settings_back_button_bg)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    fun switchCard(
        title: String,
        subtitle: String,
        checked: Boolean,
        enabled: Boolean = true,
        onCheckedChange: (Boolean) -> Unit
    ): SwitchCard = SwitchCard(title, subtitle, settingSwitch(checked, enabled, onCheckedChange))

    inner class SwitchCard internal constructor(
        title: String,
        subtitle: String,
        val toggle: CheckedTextView,
    ) : LinearLayout(activity) {
        init {
            styleRow()
            alpha = if (toggle.isEnabled) 1f else 0.5f
            addView(cardTexts(title, subtitle))
            addView(toggle)
        }
    }

    fun settingSwitch(
        checked: Boolean,
        enabled: Boolean = true,
        onCheckedChange: (Boolean) -> Unit,
    ): CheckedTextView = CheckedTextView(activity).apply {
        isChecked = checked
        isEnabled = enabled
        minWidth = dp(78)
        minHeight = dp(40)
        background = ContextCompat.getDrawable(activity, R.drawable.settings_switch_selector)
        isClickable = true
        isFocusable = true
        alpha = if (enabled) 1f else 0.45f
        setOnClickListener {
            if (!isEnabled) return@setOnClickListener
            onCheckedChange(!isChecked)
        }
    }

    internal fun addToggle(parent: LinearLayout, label: String, onChanged: (Boolean) -> Unit): CheckedTextView {
        val row = switchRow()
        row.addView(parameterLabel(label))
        val toggle = settingSwitch(false, onCheckedChange = onChanged)
        row.addView(toggle)
        parent.addView(row)
        return toggle
    }

    internal fun parameterLabel(label: String) = TextView(activity).apply {
        text = label
        textSize = 16f
        setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }

    internal fun addCameraHeader(parent: LinearLayout, onReset: () -> Unit, onPreview: () -> Unit): TextView {
        val row = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        val label = parameterLabel("").apply { typeface = Typeface.DEFAULT_BOLD }
        row.addView(label)
        row.addView(actionButton("重置", onReset, minWidthDp = 96, minHeightDp = 64),
            LinearLayout.LayoutParams(dp(96), dp(64)).apply { marginEnd = dp(12) })
        row.addView(actionButton("预览", onPreview, minWidthDp = 96, minHeightDp = 64),
            LinearLayout.LayoutParams(dp(96), dp(64)))
        parent.addView(row)
        return label
    }

    internal fun parameterButton(label: String, onClick: () -> Unit): View =
        actionButton(label, onClick, minWidthDp = 220, minHeightDp = 80).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(80)).apply {
                setMargins(0, dp(8), 0, dp(8))
            }
        }

    fun styleCheckBox(checkBox: CheckBox): CheckBox = checkBox.apply {
        textSize = 20f
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        includeFontPadding = false
        minHeight = dp(48)
        minWidth = dp(48)
        buttonDrawable = ContextCompat.getDrawable(activity, R.drawable.settings_checkbox_selector)
        setCompoundDrawablePadding(dp(10))
        setTextColor(ContextCompat.getColor(activity, R.color.settings_title_primary))
        setPadding(dp(2), dp(8), dp(18), dp(8))
    }

    fun styleSlider(seekBar: SeekBar): SeekBar = seekBar.apply {
        minHeight = dp(40)
        maxHeight = dp(40)
        progressDrawable = ContextCompat.getDrawable(activity, R.drawable.settings_slider_progress)
        thumb = ContextCompat.getDrawable(activity, R.drawable.settings_slider_thumb)
        splitTrack = false
        thumbOffset = dp(9)
        setPadding(0, 0, 0, 0)
    }

    fun header(title: String, onBackClick: () -> Unit): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(24), 0, dp(24))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(104))

        addView(backButton(onBackClick))
        addView(TextView(activity).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.settings_title_size))
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            setPadding(dp(20), 0, 0, 0)
            setTextColor(ContextCompat.getColor(activity, R.color.settings_title_primary))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    fun dropdownField(
        title: String,
        labels: List<String>,
        selectedIndex: Int,
        onSelected: (Int) -> Unit,
        canSelect: ((Int) -> Boolean)? = null,
        widthDp: Int? = null,
    ): DropdownFieldView = DropdownFieldView(title, labels, selectedIndex, onSelected, canSelect).apply {
        layoutParams = if (widthDp == null) {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        } else {
            LinearLayout.LayoutParams(dp(widthDp), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    inner class DropdownFieldView internal constructor(
        private val title: String,
        private val labels: List<String>,
        selectedIndex: Int,
        private val onSelected: (Int) -> Unit,
        private val canSelect: ((Int) -> Boolean)?
    ) : LinearLayout(activity) {
        private val labelView = TextView(activity)
        private val chevronView = ImageView(activity)
        private var choices: AlertDialog? = null
        private var currentIndex = selectedIndex.coerceIn(0, labels.lastIndex.coerceAtLeast(0))

        init {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            background = ContextCompat.getDrawable(activity, R.drawable.settings_field_bg)
            isClickable = true
            isFocusable = true
            setPadding(dp(18), dp(12), dp(14), dp(12))

            labelView.apply {
                textSize = 18f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                includeFontPadding = false
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(ContextCompat.getColor(activity, R.color.settings_title_primary))
            }
            addView(labelView, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            chevronView.apply {
                setImageResource(R.drawable.ic_expand_more)
                imageTintList = ContextCompat.getColorStateList(activity, R.color.settings_spinner_chevron)
                alpha = 0.9f
                scaleType = ImageView.ScaleType.CENTER
            }
            addView(chevronView, LayoutParams(dp(18), dp(18)).apply { marginStart = dp(10) })

            labelView.text = labels.getOrNull(currentIndex)
            setOnClickListener { showChoices() }
        }

        fun select(index: Int) {
            if (index == currentIndex) return
            currentIndex = index
            labelView.text = labels.getOrNull(index)
            choices?.listView?.setItemChecked(index, true)
        }

        override fun onDetachedFromWindow() {
            choices?.dismiss()
            choices = null
            super.onDetachedFromWindow()
        }

        private fun showChoices() {
            if (labels.isEmpty() || choices != null || !isAttachedToWindow) return
            choices = MaterialAlertDialogBuilder(activity)
                .setTitle(title)
                .setSingleChoiceItems(labels.toTypedArray(), currentIndex) { dialog, index ->
                    if (dialog !== choices || !isAttachedToWindow) return@setSingleChoiceItems
                    if (index != currentIndex) {
                        if (canSelect?.invoke(index) == false) {
                            // The list has already moved its check mark before calling us.
                            choices?.listView?.setItemChecked(currentIndex, true)
                            return@setSingleChoiceItems
                        }
                        onSelected(index)
                    }
                    dialog.dismiss()
                }
                .setNegativeButton("取消", null)
                .setOnDismissListener { if (choices === it) choices = null }
                .show()
        }
    }

    fun fullScreenParams() = FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT
    )

    fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density + 0.5f).toInt()
}
