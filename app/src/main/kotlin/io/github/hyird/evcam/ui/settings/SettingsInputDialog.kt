package io.github.hyird.evcam.ui.settings

import android.text.InputType
import android.view.LayoutInflater
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.hyird.evcam.databinding.DialogSettingInputBinding
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch

/** Return an error from [onSubmit] to keep the field open for correction. */
internal fun SettingsActivity.showInputDialog(
    title: String,
    value: String,
    inputType: Int = InputType.TYPE_CLASS_NUMBER,
    message: String? = null,
    hint: String? = null,
    confirmText: String = "确定",
    onSubmit: (String) -> String?,
): AlertDialog {
    val builder = MaterialAlertDialogBuilder(this)
    val binding = DialogSettingInputBinding.inflate(LayoutInflater.from(builder.context))
    binding.description.isVisible = message != null
    binding.description.text = message
    binding.input.apply {
        this.inputType = inputType
        this.hint = hint
        setText(value)
        if (inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_NUMBER) selectAll()
    }
    val dialog = builder
        .setTitle(title)
        .setView(binding.root)
        .setPositiveButton(confirmText, null)
        .setNegativeButton("取消", null)
        .show()
    val lifetime = homeScope.launch {
        try {
            awaitCancellation()
        } finally {
            dialog.dismiss()
        }
    }
    dialog.setOnDismissListener { lifetime.cancel() }
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        if (!dialog.isShowing || !lifetime.isActive) return@setOnClickListener
        val error = onSubmit(binding.input.text?.toString()?.trim().orEmpty())
        if (error == null) {
            dialog.dismiss()
        } else {
            binding.field.error = error
            binding.input.requestFocus()
        }
    }
    return dialog
}
