package io.github.hyird.evcam.service.keepalive

import android.content.Context
import io.github.hyird.evcam.platform.settings.SettingsFailure
import io.github.hyird.evcam.platform.settings.SettingsStore
import io.github.hyird.evcam.service.CameraForegroundService
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/** Diagnostic runtime timestamps kept purely in memory without disk churn. */
object KeepAliveStatus {
    private data class Snapshot(
        val trigger: String = "无",
        val triggerMs: Long = 0L,
        val workerMs: Long = 0L,
        val createdMs: Long = 0L,
        val destroyedMs: Long = 0L,
    )

    private val format = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", Locale.US)
    private val state = AtomicReference(Snapshot())

    private inline fun update(transform: (Snapshot) -> Snapshot) {
        while (true) {
            val prev = state.get()
            if (state.compareAndSet(prev, transform(prev))) return
        }
    }

    fun recordTrigger(context: Context, source: String, reason: String) {
        val now = System.currentTimeMillis()
        update { it.copy(trigger = "$source/$reason", triggerMs = now) }
    }

    fun recordWorker(context: Context) {
        val now = System.currentTimeMillis()
        update { it.copy(workerMs = now) }
    }

    fun recordServiceCreated(context: Context) {
        val now = System.currentTimeMillis()
        update { it.copy(createdMs = now) }
    }

    fun recordServiceDestroyed(context: Context) {
        val now = System.currentTimeMillis()
        update { it.copy(destroyedMs = now) }
    }

    fun summary(context: Context): String {
        val current = state.get()
        fun time(ms: Long): String =
            if (ms == 0L) "无" else format.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

        val issue = when (SettingsStore.persistence(context).value.failure) {
            is SettingsFailure.Corrupt -> "设置已损坏，已保留原文件"
            is SettingsFailure.NewerVersion -> "设置来自更高版本，已保留原文件"
            is SettingsFailure.Read -> "设置读取失败，已保留原文件"
            is SettingsFailure.Write -> "设置写入失败"
            null -> null
        }
        val wake = when {
            issue != null -> "已停用（$issue）"
            !ManualExit.canRestart(context) -> "已关闭"
            CameraForegroundService.isRunning -> "服务运行中"
            KeepAliveStarter.listening -> "等待唤醒"
            else -> "等待系统调度"
        }
        val accessibility = KeepAliveAccessibilityService.runningMinutes()?.let { "运行 $it 分钟" } ?: "未连接"
        return "后台恢复：$wake；无障碍：$accessibility\n" +
            "最后触发：${current.trigger} ${time(current.triggerMs)}\n" +
            "定期检查：${time(current.workerMs)}\n" +
            "服务创建：${time(current.createdMs)}；销毁：${time(current.destroyedMs)}"
    }
}
