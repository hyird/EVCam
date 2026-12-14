package io.github.hyird.evcam.service.status

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import io.github.hyird.evcam.R
import io.github.hyird.evcam.domain.camera.CameraStatus
import io.github.hyird.evcam.plugin.StatusBarContract
import io.github.hyird.evcam.service.CameraForegroundService
import io.github.hyird.evcam.ui.main.MainActivity

internal class CameraNotificationHelper(private val service: CameraForegroundService) {
    private val manager = requireNotNull(service.getSystemService(NotificationManager::class.java))
    private val openApp = PendingIntent.getActivity(
        service, 0,
        Intent(service, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE,
    )

    fun startForeground(status: RecordingUiState) {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "EVCam 录制状态", NotificationManager.IMPORTANCE_LOW)
        )
        service.startForeground(StatusBarContract.NOTIFICATION_ID, build(status, hidden = false))
    }

    fun update(status: RecordingUiState) = post(status, hidden = false)

    fun close() {
        // Flyme v1 has no removal callback. Retire the icon before Android removes the notification.
        try {
            post(RecordingUiState(CameraStatus("相机服务已停止")), hidden = true)
        } finally {
            service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
            // Android may already have cleared the foreground ID before calling onDestroy.
            manager.cancel(StatusBarContract.NOTIFICATION_ID)
        }
    }

    private fun post(status: RecordingUiState, hidden: Boolean) {
        try {
            manager.notify(StatusBarContract.NOTIFICATION_ID, build(status, hidden))
        } catch (error: SecurityException) {
            Log.w("CameraNotification", "Cannot update recording notification", error)
        }
    }

    private fun build(status: RecordingUiState, hidden: Boolean): Notification {
        val camera = status.camera
        val summary = status.label
        val details = if (camera.notice.isBlank() || camera.text.contains(camera.notice)) camera.text
            else "${camera.notice}\n${camera.text}"
        return NotificationCompat.Builder(service, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_name)
            .setContentTitle("EVCam · $summary")
            .setContentText(camera.notice.ifBlank { camera.text })
            .setStyle(NotificationCompat.BigTextStyle().bigText(details))
            // Flyme 展开状态栏卡片时还会发送通知的 contentIntent。只允许显式按钮打开预览。
            .addAction(R.drawable.ic_stat_name, "打开主界面", openApp)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addExtras(StatusBarContract.extras(service, status, summary, hidden))
            .build()
    }

    private companion object { const val CHANNEL_ID = "camera" }
}
