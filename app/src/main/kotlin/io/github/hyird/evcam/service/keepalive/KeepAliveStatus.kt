package io.github.hyird.evcam.service.keepalive

import android.content.Context
import io.github.hyird.evcam.service.CameraForegroundService
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object KeepAliveStatus {
    private val format = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", Locale.US)
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("keep_alive_status", Context.MODE_PRIVATE)

    fun recordTrigger(context: Context, source: String, reason: String) {
        prefs(context).edit().putString("trigger", "$source/$reason").putLong("trigger_ms", System.currentTimeMillis()).apply()
    }

    fun recordWorker(context: Context) = prefs(context).edit().putLong("worker_ms", System.currentTimeMillis()).apply()
    fun recordServiceCreated(context: Context) = prefs(context).edit().putLong("created_ms", System.currentTimeMillis()).apply()
    fun recordServiceDestroyed(context: Context) = prefs(context).edit().putLong("destroyed_ms", System.currentTimeMillis()).apply()

    fun summary(context: Context): String {
        val prefs = prefs(context)
        fun time(key: String): String {
            val value = prefs.getLong(key, 0L)
            return if (value == 0L) "无" else format.format(Instant.ofEpochMilli(value).atZone(ZoneId.systemDefault()))
        }
        val wake = when {
            !ManualExit.canRestart(context) -> "已关闭"
            CameraForegroundService.isRunning -> "服务运行中"
            KeepAliveStarter.listening -> "等待唤醒"
            else -> "等待系统调度"
        }
        val accessibility = KeepAliveAccessibilityService.runningMinutes()?.let { "运行 $it 分钟" } ?: "未连接"
        return "后台恢复：$wake；无障碍：$accessibility\n" +
            "最后触发：${prefs.getString("trigger", "无")} ${time("trigger_ms")}\n" +
            "定期检查：${time("worker_ms")}\n" +
            "服务创建：${time("created_ms")}；销毁：${time("destroyed_ms")}"
    }
}
