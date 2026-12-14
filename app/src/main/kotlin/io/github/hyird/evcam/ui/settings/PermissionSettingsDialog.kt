package io.github.hyird.evcam.ui.settings

import android.Manifest
import android.content.Context
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.hyird.evcam.R
import io.github.hyird.evcam.permissions.AdbPermissionHelper
import io.github.hyird.evcam.permissions.SystemWhitelistHelper
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object PermissionSettingsDialog {
    // Preserve click order from preparation through cleanup, even across page replacement.
    private val actions = Mutex()

    fun createPageView(
        context: Context,
        showCloseButton: Boolean = false,
        showTitle: Boolean = true,
        onClose: (() -> Unit)? = null
    ): View {
        val views = PermissionDialogViews(context)
        val root = views.rootScroll()
        val content = views.contentColumn()
        root.addView(content)

        if (showTitle) {
            content.addView(views.title("权限设置"))
        }
        content.addView(views.description("请确保以下权限已授予，以保证应用正常运行"))
        content.addView(adbCard(context, views))
        content.addView(views.sectionTitle("基础权限"))
        content.addView(views.permissionRow("相机权限", "用于录制视频和预览", { PermissionStatusChecker.hasCameraPermission(context) }) {
            PermissionSettingsNavigator.requestRuntimePermissions(context, arrayOf(Manifest.permission.CAMERA))
        })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            content.addView(views.permissionRow("通知权限", "用于显示前台录制服务通知", { PermissionStatusChecker.hasNotificationPermission(context) }) {
                PermissionSettingsNavigator.requestRuntimePermissions(context, arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            })
        }
        content.addView(views.permissionRow("媒体文件权限", "用于读取录像和图片回放列表", { PermissionStatusChecker.hasMediaPermissions(context) }) {
            PermissionSettingsNavigator.requestRuntimePermissions(context, PermissionStatusChecker.mediaPermissions())
        })

        content.addView(views.sectionTitle("高级权限"))
        content.addView(views.permissionRow("所有文件访问权限", "用于访问U盘和公共目录", PermissionStatusChecker::hasAllFilesAccess) {
            PermissionSettingsNavigator.openManageAllFiles(context)
        })
        content.addView(views.permissionRow("悬浮窗权限", "用于悬浮窗和后台唤醒", { PermissionStatusChecker.canDrawOverlays(context) }) {
            PermissionSettingsNavigator.openOverlaySettings(context)
        })
        content.addView(views.permissionRow("无障碍服务", "识别前台窗口，用于全景和泊车避让", { PermissionStatusChecker.isAccessibilityEnabled(context) }, "去启用") {
            PermissionSettingsNavigator.openAccessibilitySettings(context)
        })
        content.addView(views.permissionRow("使用情况访问权限", "全景/泊车避让需要检测前台应用", { PermissionStatusChecker.hasUsageStatsPermission(context) }) {
            PermissionSettingsNavigator.openUsageStatsSettings(context)
        })
        content.addView(views.permissionRow("电池优化", "关闭可防止应用被系统休眠", { PermissionStatusChecker.isIgnoringBatteryOptimizations(context) }, "去设置") {
            PermissionSettingsNavigator.requestIgnoreBatteryOptimizations(context)
        })

        views.refreshPermissions()
        content.addView(views.sectionTitle("系统级保活"))
        content.addView(systemWhitelistCard(context, views))
        if (showCloseButton) {
            val closeButton = views.button("关闭").apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = views.dp(8)
                }
            }
            closeButton.setOnClickListener { onClose?.invoke() }
            content.addView(closeButton)
        }
        return root
    }

    private fun adbCard(context: Context, views: PermissionDialogViews): View {
        val log = views.logView()
        val button = views.button("一键获取权限")
        val card = views.verticalCard()
        card.addView(views.cardTitle("ADB 一键获取权限"))
        card.addView(views.cardSubtitle("通过本机 ADB (localhost:5555) 自动授予所有权限"))
        card.addView(button)
        card.addView(log.container)
        button.setOnClickListener {
            runAction(button, log, "正在执行...") {
                val success = AdbPermissionHelper(context).grantAllPermissions(log::append)
                views.refreshPermissions()
                Toast.makeText(context, if (success) "权限获取完成" else "部分权限获取失败", Toast.LENGTH_SHORT).show()
            }
        }
        return card
    }

    private fun systemWhitelistCard(context: Context, views: PermissionDialogViews): View {
        val whitelistLog = views.logView()
        val restoreLog = views.logView()
        val setupButton = views.button("一键配置")
        val restoreButton = views.button("恢复系统白名单")
        val card = views.verticalCard()
        card.addView(views.cardTitle("银河E5（E245）系统白名单"))
        card.addView(views.cardSubtitle("将 EVCam 添加到车机系统启动列表和后台白名单，防止深度睡眠后被杀"))
        card.addView(setupButton)
        card.addView(whitelistLog.container)
        card.addView(restoreButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = views.dp(8)
        })
        card.addView(restoreLog.container)

        setupButton.setOnClickListener {
            showWhitelistRiskDialog(context, views) {
                runWhitelist(context, setupButton, whitelistLog, restore = false)
            }
        }
        restoreButton.setOnClickListener {
            MaterialAlertDialogBuilder(context, R.style.Theme_Cam_MaterialAlertDialog)
                .setTitle("恢复确认")
                .setMessage("此操作将从备份恢复车机系统白名单配置，恢复后需要重启车机。确认恢复？")
                .setPositiveButton("确认恢复") { _, _ -> runWhitelist(context, restoreButton, restoreLog, restore = true) }
                .setNegativeButton("取消", null)
                .show()
        }
        return card
    }

    private fun runWhitelist(context: Context, button: Button, log: PermissionLogViews, restore: Boolean) {
        runAction(button, log, if (restore) "正在恢复..." else "正在执行...") {
            val helper = SystemWhitelistHelper(context)
            val success = if (restore) helper.executeWhitelistRestore(log::append) else helper.executeWhitelistSetup(log::append)
            Toast.makeText(context, if (success) "执行完成，请重启车机" else "执行失败，请查看日志", Toast.LENGTH_SHORT).show()
        }
    }

    private fun runAction(button: Button, log: PermissionLogViews, label: String, action: suspend () -> Unit) {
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
            log.show()
            log.text.text = ""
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

    private fun showWhitelistRiskDialog(context: Context, views: PermissionDialogViews, onConfirmed: () -> Unit) {
        val builder = MaterialAlertDialogBuilder(context, R.style.Theme_Cam_MaterialAlertDialog)
        val box = LinearLayout(builder.context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(views.dp(24), views.dp(12), views.dp(24), 0)
        }
        box.addView(TextView(builder.context).apply {
            setTextAppearance(R.style.MaterialAlertDialog_Cam_Body)
            text = "此操作将修改车机系统分区配置文件，请仔细确认：\n\n" +
                "1. 仅适用于银河E5（E245）车机\n" +
                "2. 需要设备已打开USB调试\n" +
                "3. 将修改 system/vendor 分区配置文件\n" +
                "4. 修改前会自动备份原文件\n" +
                "5. 修改完成后需要重启车机才能生效\n" +
                "6. 如果设备不是 E245，脚本会自动检测并中止"
            setTextColor(views.color(R.color.dialog_guide_content))
        })
        val check = CheckBox(builder.context).apply {
            text = "我已知晓风险，确认继续"
            textSize = 18f
            minHeight = views.dp(48)
            setTextColor(views.color(R.color.dialog_guide_title))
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
}
