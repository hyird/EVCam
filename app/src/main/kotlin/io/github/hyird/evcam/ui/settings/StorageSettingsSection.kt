package io.github.hyird.evcam.ui.settings

import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import io.github.hyird.evcam.R
import io.github.hyird.evcam.domain.settings.SettingsCategory
import io.github.hyird.evcam.platform.settings.StorageCleanupSettings
import io.github.hyird.evcam.platform.storage.StoragePathHelper
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation
import io.github.hyird.evcam.service.CameraServiceCommands
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class StorageSettingsSection(
    private val activity: SettingsActivity,
    private val cards: SettingsCardFactory,
) {
    private val debugDialogs = StorageDebugDialogController(activity, cards)

    fun create(): View {
        val row = cards.cardContainer()
        val header = cards.cardTexts(
            "录像存储与空间清理",
            storageSubtitle("正在读取存储信息…"),
            0,
            useWeight = false
        )
        val summaryText = header.getChildAt(1) as TextView
        row.addView(header)
        val locationRow = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val app = activity.applicationContext
        var refreshJob: Job? = null
        var reloadOptions = true
        fun refresh(detectUsb: Boolean = false) {
            refreshJob?.cancel()
            refreshJob = activity.homeScope.launch {
                if (detectUsb) {
                    reloadOptions = true
                    debugDialogs.show {
                        reloadOptions = true
                        refresh()
                    }
                }
                if (reloadOptions) {
                    val labels = withContext(Dispatchers.IO) { StoragePathHelper.storageOptions(app) }
                    locationRow.removeAllViews()
                    locationRow.addView(locationDropdown(labels) { refresh() })
                    reloadOptions = false
                }
                val summary = withContext(Dispatchers.IO) { StorageCleanupSettings.summary(app) }
                summaryText.text = storageSubtitle(summary)
            }
        }
        row.addView(locationRow)
        row.addView(usbDetectionRow { refresh(detectUsb = true) })
        row.addView(reservedSpaceRow { refresh() })
        refresh()
        return row
    }

    private fun usbDetectionRow(onDetect: () -> Unit): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, cards.dp(8), 0, cards.dp(8))
        }
        row.addView(TextView(activity).apply {
            text = "U盘检测"
            textSize = 16f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(cards.actionButton("检测", onDetect, minWidthDp = 140, minHeightDp = 72), LinearLayout.LayoutParams(cards.dp(140), ViewGroup.LayoutParams.WRAP_CONTENT))
        return row
    }

    private fun reservedSpaceRow(onChanged: () -> Unit): View {
        val inputRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, cards.dp(8), 0, 0)
        }
        val label = TextView(activity).apply {
            text = reserveLabel()
            textSize = 16f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }
        inputRow.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val reserve = cards.actionButton("设置", {
            editReserve { value ->
                StorageCleanupSettings.setReservedSpaceGb(activity, value)
                CameraServiceCommands.notifySettingsChanged(activity, SettingsCategory.STORAGE)
                onChanged()
                label.text = reserveLabel()
            }
        }, minWidthDp = 140, minHeightDp = 72)
        inputRow.addView(reserve)
        return inputRow
    }

    private fun reserveLabel(): String = "预留空间：${StorageCleanupSettings.reservedSpaceGb(activity)} GB"

    private fun editReserve(onSave: (Int) -> Unit) {
        val previous = StorageCleanupSettings.reservedSpaceGb(activity)
        val max = StorageCleanupSettings.MAX_RESERVED_SPACE_GB
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            setText(previous.toString())
            selectAll()
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("预留空间（GB）")
            .setMessage("请输入 0 至 $max。增大预留空间可能清理更多旧录像。设为 0 可关闭自动清理。")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = input.text.toString().toIntOrNull()
            if (value == null || value !in 0..max) {
                input.error = "请输入 0 至 $max 的整数"
                return@setOnClickListener
            }
            if (value != previous) onSave(value)
            dialog.dismiss()
        }
    }

    private fun storageSubtitle(summary: String): String =
        "录制中更改位置后，从下一段开始写入新目录。U 盘不可用时改用内部存储，恢复后从下一段切回。\n" +
            "清理时会为下一段预留空间，跳过已锁定的录像、最新分段和旧版录像。设为 0 关闭自动清理。\n" +
            summary

    private fun locationDropdown(labels: List<String>, onChanged: () -> Unit): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setPadding(0, cards.dp(8), 0, cards.dp(8))
        }
        row.addView(TextView(activity).apply {
            text = "首选存储位置"
            textSize = 16f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val dropdown = cards.dropdownField(
            labels = labels,
            selectedIndex = StoragePathHelper.preferredLocation(activity).ordinal,
            canSelect = { position ->
                val allowed = StorageLocation.entries[position] != StorageLocation.PUBLIC_DCIM ||
                    PermissionStatusChecker.hasAllFilesAccess()
                if (!allowed) Toast.makeText(activity, "请先授予所有文件访问权限", Toast.LENGTH_SHORT).show()
                allowed
            },
            onSelected = { position ->
                StoragePathHelper.saveLocation(activity, StorageLocation.entries[position])
                CameraServiceCommands.notifySettingsChanged(activity, SettingsCategory.STORAGE)
                onChanged()
            },
            widthDp = 240,
        )
        row.addView(dropdown, LinearLayout.LayoutParams(cards.dp(240), ViewGroup.LayoutParams.WRAP_CONTENT))
        row.setOnClickListener { dropdown.performClick() }
        return row
    }
}
