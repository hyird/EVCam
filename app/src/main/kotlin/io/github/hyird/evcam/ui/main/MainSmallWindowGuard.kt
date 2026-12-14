package io.github.hyird.evcam.ui.main

import android.app.ActivityManager
import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import io.github.hyird.evcam.platform.log.AppLog

internal class MainSmallWindowGuard(private val activity: AppCompatActivity) {
    fun closeIfLaunchedInSmallWindow(reason: String): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return true
        val multiWindow = activity.isInMultiWindowMode
        val smallWindow = multiWindow || isCurrentConfigurationInFlymeSmallWindow() || isCurrentWindowPortraitLike()
        val task = currentSmallWindowTask(smallWindow)
        if (!smallWindow && task == null) return false
        AppLog.w(
            TAG,
            "main preview launched in small window, closing task reason=$reason " +
                "multiWindow=$multiWindow taskId=${activity.taskId}"
        )
        finishCurrentTaskFromSmallWindow(task)
        return true
    }

    fun restoreMainWindowMode() {
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        WindowInsetsControllerCompat(activity.window, activity.window.decorView)
            .show(WindowInsetsCompat.Type.systemBars())
    }

    private fun isCurrentConfigurationInFlymeSmallWindow(): Boolean = runCatching {
        val windowConfiguration = activity.resources.configuration.javaClass.methods
            .firstOrNull { it.name == "getWindowConfiguration" && it.parameterTypes.isEmpty() }
            ?.invoke(activity.resources.configuration)
            ?: return@runCatching false
        val description = windowConfiguration.toString()
        val mode = runCatching {
            windowConfiguration.javaClass.getMethod("getWindowingMode").invoke(windowConfiguration) as? Int
        }.getOrNull()
        description.contains("flyme-mini-window", ignoreCase = true) || mode == FLYME_MINI_WINDOW_MODE
    }.onFailure {
        AppLog.d(TAG, "small window configuration check unavailable: ${it.javaClass.simpleName}")
    }.getOrDefault(false)

    private fun currentSmallWindowTask(smallWindow: Boolean): ActivityManager.AppTask? = runCatching {
        val manager = activity.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        manager.appTasks.firstOrNull { task ->
            val info = task.taskInfo ?: return@firstOrNull false
            info.taskId == activity.taskId && (smallWindow || info.toString().contains("flyme-mini-window", ignoreCase = true))
        }
    }.onFailure {
        AppLog.w(TAG, "small window task check failed", it)
    }.getOrNull()

    private fun isCurrentWindowPortraitLike(): Boolean {
        val decorWidth = activity.window.decorView.width
        val decorHeight = activity.window.decorView.height
        if (decorWidth > 0 && decorHeight > decorWidth) return true
        val metrics = activity.resources.displayMetrics
        return metrics.widthPixels > 0 && metrics.heightPixels > 0 && metrics.heightPixels > metrics.widthPixels
    }

    private fun finishCurrentTaskFromSmallWindow(task: ActivityManager.AppTask?) {
        if (task != null) {
            runCatching { task.finishAndRemoveTask() }
                .onSuccess { return }
                .onFailure { AppLog.w(TAG, "remove current small-window task failed", it) }
        }
        activity.finishAffinity()
        activity.finishAndRemoveTask()
    }

    private companion object {
        private const val TAG = "MainActivity"
        private const val FLYME_MINI_WINDOW_MODE = 11
    }
}
