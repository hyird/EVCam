package io.github.hyird.evcam.ui.settings

import android.Manifest
import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.hyird.evcam.R
import io.github.hyird.evcam.permissions.AdbPermissionHelper
import io.github.hyird.evcam.permissions.PermissionStatusChecker
import io.github.hyird.evcam.permissions.SystemWhitelistHelper
import io.github.hyird.evcam.platform.settings.StartupSettings
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class PermissionSettingsSection(
    private val activity: SettingsActivity,
    private val cards: SettingsCardFactory,
) {
    private val refreshers = mutableListOf<() -> Unit>()

    fun create(): View {
        val content = object : LinearLayout(activity) {
            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                // Covers both runtime permission prompts and the system settings screens.
                if (hasWindowFocus) refreshPermissions()
            }
        }.apply { orientation = LinearLayout.VERTICAL }
        content.addView(cards.cardSubtitle("请确保以下权限已授予，以保证应用正常运行").apply {
            setPadding(0, 0, 0, cards.dp(16))
        })
        content.addView(adbCard())
        content.addView(g2dOptimizationCard())
        content.addView(sectionTitle("基础权限"))
        content.addView(permissionRow("相机权限", "用于录制视频和预览", PermissionStatusChecker::hasCameraPermission) {
            PermissionSettingsNavigator.requestRuntimePermissions(activity, arrayOf(Manifest.permission.CAMERA))
        })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            content.addView(permissionRow("通知权限", "用于显示前台录制服务通知", PermissionStatusChecker::hasNotificationPermission) {
                PermissionSettingsNavigator.requestRuntimePermissions(activity, arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            })
        }
        content.addView(permissionRow("媒体文件权限", "用于读取录像和图片回放列表", PermissionStatusChecker::hasMediaPermissions) {
            PermissionSettingsNavigator.requestRuntimePermissions(activity, PermissionStatusChecker.mediaPermissions())
        })

        content.addView(sectionTitle("高级权限"))
        content.addView(permissionRow("所有文件访问权限", "用于访问U盘和公共目录", { PermissionStatusChecker.hasAllFilesAccess() }) {
            PermissionSettingsNavigator.openManageAllFiles(activity)
        })
        content.addView(permissionRow("悬浮窗权限", "用于悬浮窗和后台唤醒", PermissionStatusChecker::canDrawOverlays) {
            PermissionSettingsNavigator.openOverlaySettings(activity)
        })
        content.addView(permissionRow("无障碍服务", "识别前台窗口，用于全景和泊车避让", PermissionStatusChecker::isAccessibilityEnabled, "去启用") {
            PermissionSettingsNavigator.openAccessibilitySettings(activity)
        })
        content.addView(permissionRow("使用情况访问权限", "全景/泊车避让需要检测前台应用", PermissionStatusChecker::hasUsageStatsPermission) {
            PermissionSettingsNavigator.openUsageStatsSettings(activity)
        })
        content.addView(permissionRow("电池优化", "关闭可防止应用被系统休眠", PermissionStatusChecker::isIgnoringBatteryOptimizations, "去设置") {
            PermissionSettingsNavigator.requestIgnoreBatteryOptimizations(activity)
        })

        content.addView(sectionTitle("系统级保活"))
        content.addView(systemWhitelistCard())
        refreshPermissions()
        return content
    }

    private fun sectionTitle(title: String) = cards.cardTitle(title).apply {
        setPadding(0, cards.dp(8), 0, cards.dp(16))
    }

    private fun refreshPermissions() = refreshers.forEach { it() }

    private fun permissionRow(
        title: String,
        description: String,
        isGranted: (Context) -> Boolean,
        buttonText: String = "去授权",
        onClick: () -> Unit,
    ): View {
        val action = cards.actionButton(buttonText, onClick)
        refreshers.add {
            val granted = isGranted(activity)
            action.text = if (granted) "已授权" else buttonText
            action.isEnabled = !granted
        }
        return cards.cardRow().apply {
            addView(cards.cardTexts(title, description))
            addView(action)
        }
    }

    private fun adbCard(): View {
        val log = ActionLog()
        val button = cards.actionButton("一键获取权限")
        button.setOnClickListener {
            runAction(button, log, "正在执行...") {
                val success = AdbPermissionHelper(activity).grantAllPermissions(log::append)
                refreshPermissions()
                Toast.makeText(activity, if (success) "权限获取完成" else "部分权限获取失败", Toast.LENGTH_SHORT).show()
            }
        }
        return cards.cardContainer().apply {
            addView(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(cards.cardTexts("ADB 一键获取权限", "通过本机 ADB (localhost:5555) 自动授予所有权限"))
                addView(button)
            })
            addView(log)
        }
    }

    private fun g2dOptimizationCard(): View {
        val log = ActionLog()
        val button = cards.actionButton("一键优化")
        button.setOnClickListener {
            runAction(button, log, "正在优化...") {
                val success = AdbPermissionHelper(activity).optimizeG2dAffinity(log::append)
                Toast.makeText(
                    activity,
                    if (success) "优化已完成（重启后恢复默认）" else "优化未完成，请查看日志",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
        val autoSwitch = cards.settingSwitch(StartupSettings.isAutoOptimizeG2d(activity)) { checked ->
            StartupSettings.setAutoOptimizeG2d(activity, checked)
        }
        refreshers.add {
            autoSwitch.isChecked = StartupSettings.isAutoOptimizeG2d(activity)
        }
        val autoRow = cards.switchRow {
            autoSwitch.performClick()
        }.apply {
            setPadding(0, cards.dp(16), 0, 0)
            addView(cards.cardTexts("启动时自动优化", "服务启动或唤醒时自动应用此调度优化（需本机 ADB 具备权限）"))
            addView(autoSwitch)
        }
        return cards.cardContainer().apply {
            addView(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(cards.cardTexts(
                    "一键优化",
                    "临时优化录像相关系统调度，减轻高负载掉帧。不修改系统分区，重启车机后恢复默认。",
                ))
                addView(button)
            })
            addView(autoRow)
            addView(log)
        }
    }

    private fun systemWhitelistCard(): View {
        val setupLog = ActionLog()
        val restoreLog = ActionLog()
        val setupButton = cards.actionButton("一键配置")
        val restoreButton = cards.actionButton("恢复系统白名单")
        setupButton.setOnClickListener {
            showWhitelistRiskDialog { runWhitelist(setupButton, setupLog, restore = false) }
        }
        restoreButton.setOnClickListener {
            MaterialAlertDialogBuilder(activity)
                .setTitle("恢复确认")
                .setMessage("将从备份恢复系统白名单。$ROOT_NOTICE\n\n恢复后请重启车机。")
                .setPositiveButton("确认恢复") { _, _ -> runWhitelist(restoreButton, restoreLog, restore = true) }
                .setNegativeButton("取消", null)
                .show()
        }
        return cards.cardContainer().apply {
            addView(cards.cardTexts(
                "银河E5（E245）系统白名单",
                "将 EVCam 添加到车机系统启动列表和后台白名单。配置和恢复时会检查 ADB shell 权限，必要时尝试切换到 root。",
                useWeight = false,
            ))
            addView(LinearLayout(activity).apply {
                setPadding(0, cards.dp(16), 0, 0)
                addView(setupButton, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                    marginEnd = cards.dp(16)
                })
                addView(restoreButton, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            })
            addView(setupLog)
            addView(restoreLog)
        }
    }

    private fun runWhitelist(button: TextView, log: ActionLog, restore: Boolean) {
        runAction(button, log, if (restore) "正在恢复..." else "正在执行...") {
            val helper = SystemWhitelistHelper(activity)
            val success = if (restore) helper.executeWhitelistRestore(log::append) else helper.executeWhitelistSetup(log::append)
            Toast.makeText(activity, if (success) "执行完成，请重启车机" else "执行失败，请查看日志", Toast.LENGTH_SHORT).show()
        }
    }

    private fun runAction(button: TextView, log: ActionLog, label: String, action: suspend () -> Unit) {
        if (!button.isEnabled) return
        val owner = button.findViewTreeLifecycleOwner() ?: return
        owner.lifecycleScope.launch {
            // Settings replaces this page without destroying its activity.
            val listener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) = Unit
                override fun onViewDetachedFromWindow(view: View) = cancel()
            }
            button.addOnAttachStateChangeListener(listener)
            val previousLabel = button.text
            button.isEnabled = false
            button.text = label
            log.reset()
            try {
                actions.withLock { action() }
            } finally {
                button.removeOnAttachStateChangeListener(listener)
                if (button.isAttachedToWindow) {
                    button.isEnabled = true
                    button.text = previousLabel
                }
            }
        }
    }

    private fun showWhitelistRiskDialog(onConfirmed: () -> Unit) {
        val builder = MaterialAlertDialogBuilder(activity)
        val box = LinearLayout(builder.context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(cards.dp(24), cards.dp(12), cards.dp(24), 0)
        }
        box.addView(TextView(builder.context).apply {
            setTextAppearance(R.style.MaterialAlertDialog_Cam_Body)
            text = "此操作将修改车机系统分区配置文件，请仔细确认：\n\n" +
                "1. 仅适用于银河E5（E245）车机\n" +
                "2. 需要开启 USB 调试。$ROOT_NOTICE\n" +
                "3. 将修改 system/vendor 分区配置文件\n" +
                "4. 修改前会自动备份原文件\n" +
                "5. 修改完成后需要重启车机才能生效\n" +
                "6. 如果设备不是 E245，脚本会自动检测并中止"
        })
        val check = MaterialCheckBox(builder.context).apply {
            text = "我已知晓风险，确认继续"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.settings_body_size))
            minHeight = cards.dp(48)
            setTextColor(activity.getColor(R.color.settings_title_primary))
        }
        box.addView(check)
        val dialog = builder
            .setTitle("风险提醒")
            .setView(ScrollView(builder.context).apply { addView(box) })
            .setNegativeButton("取消", null)
            .setPositiveButton("确认执行") { _, _ -> if (check.isChecked) onConfirmed() }
            .show()
        val confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        confirm.isEnabled = false
        check.setOnCheckedChangeListener { _, checked -> confirm.isEnabled = checked }
    }

    private inner class ActionLog : ScrollView(activity) {
        private val output = TextView(activity).apply {
            setTextColor(activity.getColor(R.color.settings_title_primary))
            textSize = 16f
            typeface = Typeface.MONOSPACE
        }

        init {
            visibility = View.GONE
            setPadding(cards.dp(12), cards.dp(12), cards.dp(12), cards.dp(12))
            setBackgroundResource(R.drawable.settings_field_bg)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, cards.dp(220)).apply { topMargin = cards.dp(12) }
            addView(output)
        }

        fun reset() {
            output.text = ""
            visibility = View.VISIBLE
        }

        fun append(message: String) {
            output.append(message + "\n")
            post { fullScroll(View.FOCUS_DOWN) }
        }
    }

    private companion object {
        const val ROOT_NOTICE = "若 ADB shell 不是 root，将尝试设置 root 属性并重启 adbd，必要时再尝试一次 adb root。" +
            "这会中断 ADB 连接，调试服务可能保持 root 权限。仅在确认 UID 为 0 后继续。"

        // Preserve click order from preparation through cleanup, even across page replacement.
        val actions = Mutex()
    }
}
