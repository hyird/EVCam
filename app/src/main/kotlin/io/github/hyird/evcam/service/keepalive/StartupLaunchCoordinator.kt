package io.github.hyird.evcam.service.keepalive

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.service.CameraForegroundService
import io.github.hyird.evcam.service.CameraServiceCommands
import io.github.hyird.evcam.ui.main.TransparentBootActivity

internal object StartupLaunchCoordinator {
    const val EXTRA_GENERATION = "keep_alive_generation"
    private const val TAG = "StartupLaunch"

    fun hasBootPermissions(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun start(context: Context, reason: String, preferActivity: Boolean) {
        val generation = ManualExit.generation(context)
        if (CameraForegroundService.isRunning || !ManualExit.canRestart(context, generation)) return
        if (!hasBootPermissions(context)) {
            AppLog.w(TAG, "camera permission missing, skip automatic start reason=$reason")
            return
        }
        KeepAliveStatus.recordTrigger(context, "starter", reason)
        if (preferActivity) {
            try {
                val intent = Intent(context, TransparentBootActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra(EXTRA_GENERATION, generation)
                }
                context.startActivity(intent)
                return
            } catch (error: RuntimeException) {
                AppLog.w(TAG, "transparent launch failed, trying foreground service reason=$reason", error)
            }
        }
        try {
            CameraServiceCommands.startAutomatically(context, generation)
        } catch (error: RuntimeException) {
            AppLog.e(TAG, "foreground service start failed reason=$reason", error)
        }
    }
}
