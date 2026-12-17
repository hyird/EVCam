package io.github.hyird.evcam.ui.settings

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import io.github.hyird.evcam.R
import io.github.hyird.evcam.domain.storage.formatStorageBytes
import io.github.hyird.evcam.media.camera.RecordingAccess
import io.github.hyird.evcam.media.camera.RecordingDestinationState
import io.github.hyird.evcam.permissions.PermissionStatusChecker
import io.github.hyird.evcam.platform.settings.StorageCleanupSettings
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal fun destinationSummary(state: RecordingDestinationState?): String = buildString {
    append("当前写入：").append(state?.active ?: "暂无")
    if (state?.fallingBack == true) append("（已回退内部存储）")
    state?.pending?.let { append("\n待写入：").append(it) }
}

class StorageSettingsSection(
    private val activity: SettingsActivity,
    private val cards: SettingsCardFactory,
) {
    private val debugDialogs = StorageDebugDialogController(activity)

    fun create(): View {
        val row = cards.cardContainer()
        val header = cards.cardTexts(
            "录像存储与空间清理",
            storageSubtitle("正在读取存储信息…"),
            0,
            useWeight = false
        )
        row.addView(header)
        row.addView(locationDropdown())
        row.addView(usbDetectionRow { activity.homeScope.launch { debugDialogs.show() } })
        row.addView(reservedSpaceRow())
        activity.bind(RecordingAccess.destination) { state ->
            header.subtitleView.text = storageSubtitle(destinationSummary(state))
        }
        val capacity = TextView(activity).apply {
            textSize = 16f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }
        row.addView(capacity)
        activity.bind(RecordingAccess.destination.map { it?.active }.distinctUntilChanged()) { path ->
            capacity.text = ""
            if (path != null) {
                val summary = withContext(Dispatchers.IO) {
                    val dir = File(path)
                    "写入目录可用/总空间：${formatStorageBytes(dir.usableSpace)} / ${formatStorageBytes(dir.totalSpace)}"
                }
                if (RecordingAccess.destination.value?.active == path) capacity.text = summary
            }
        }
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

    private fun reservedSpaceRow(): View {
        val inputRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, cards.dp(8), 0, 0)
        }
        val label = TextView(activity).apply {
            textSize = 16f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        }
        inputRow.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        activity.bind(activity.settings.storage) { label.text = "预留空间：${it.reservedGb} GiB" }
        val reserve = cards.actionButton("设置", {
            activity.homeScope.launch {
                editReserve(activity.settings.storage.first().reservedGb, activity.settings::setReservedSpaceGb)
            }
        }, minWidthDp = 140, minHeightDp = 72)
        inputRow.addView(reserve)
        return inputRow
    }

    private fun editReserve(previous: Int, onSave: (Int) -> Unit) {
        val max = StorageCleanupSettings.MAX_RESERVED_SPACE_GB
        activity.showInputDialog(
            title = "预留空间（GiB）",
            value = previous.toString(),
            message = "请输入 0 至 $max。增大预留空间可能清理更多旧录像。设为 0 可关闭自动清理。",
            confirmText = "保存",
        ) { text ->
            val value = text.toIntOrNull()
            if (value == null || value !in 0..max) return@showInputDialog "请输入 0 至 $max 的整数"
            if (value != previous) onSave(value)
            null
        }
    }

    private fun storageSubtitle(summary: String): String =
        "录制中更改位置后，从下一段开始写入新目录。U 盘不可用时改用内部存储，恢复后从下一段切回。\n" +
            "清理时会为下一段预留空间，跳过已锁定的录像、最新分段和旧版录像。设为 0 关闭自动清理。\n" +
            summary

    private fun locationDropdown(): View {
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
            title = "首选存储位置",
            labels = listOf("App内部", "App U盘", "公共DCIM"),
            selectedIndex = -1,
            canSelect = { position ->
                val allowed = StorageLocation.entries[position] != StorageLocation.PUBLIC_DCIM ||
                    PermissionStatusChecker.hasAllFilesAccess()
                if (!allowed) Toast.makeText(activity, "请先授予所有文件访问权限", Toast.LENGTH_SHORT).show()
                allowed
            },
            onSelected = { activity.settings.setLocation(StorageLocation.entries[it]) },
            widthDp = 240,
        )
        activity.bind(activity.settings.storage) { storage ->
            dropdown.select(StorageLocation.entries.indexOfFirst { it.name == storage.location })
        }
        row.addView(dropdown, LinearLayout.LayoutParams(cards.dp(240), ViewGroup.LayoutParams.WRAP_CONTENT))
        row.setOnClickListener { dropdown.performClick() }
        return row
    }
}
