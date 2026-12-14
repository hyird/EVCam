package io.github.hyird.evcam.ui.main

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import io.github.hyird.evcam.service.keepalive.ManualExit

internal object MainActivityLauncher {
    fun start(context: Context, logTag: String? = null) {
        if (ManualExit.isActive(context)) return
        val intent = mainIntent(context)
        val options = launchOptions()
        if (startAsCurrentUser(context, intent, options, logTag)) return
        context.startActivity(intent, options)
    }

    fun isServiceLaunch(intent: Intent): Boolean = intent.getBooleanExtra(EXTRA_SERVICE_LAUNCH, false)

    private fun mainIntent(context: Context): Intent =
        Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(EXTRA_WINDOW_MODE, WINDOW_MODE_FULL)
            putExtra(EXTRA_SERVICE_LAUNCH, true)
        }

    private fun launchOptions() = ActivityOptions.makeBasic().toBundle().apply {
        putInt(START_WINDOW_MODE_KEY, START_WINDOW_MODE_FULL)
    }

    private fun startAsCurrentUser(context: Context, intent: Intent, options: Bundle, logTag: String?): Boolean {
        return try {
            val userHandleClass = Class.forName("android.os.UserHandle")
            val currentUserId = currentUserId(logTag)
            val userHandle = userHandleClass.getDeclaredConstructor(Int::class.javaPrimitiveType).newInstance(currentUserId)
            Context::class.java.getMethod("startActivityAsUser", Intent::class.java, Bundle::class.java, userHandleClass)
                .invoke(context, intent, options, userHandle)
            true
        } catch (error: Throwable) {
            logTag?.let { Log.w(it, "startActivityAsUser failed, fallback to normal startActivity", error) }
            false
        }
    }

    private fun currentUserId(logTag: String?): Int = try {
        val activityManager = Class.forName("android.app.ActivityManager")
        activityManager.getMethod("getCurrentUser").invoke(null) as? Int ?: 0
    } catch (error: Throwable) {
        logTag?.let { Log.w(it, "getCurrentUser failed, fallback user 0", error) }
        0
    }

    private const val EXTRA_SERVICE_LAUNCH = "camera.service_launch"
    private const val EXTRA_WINDOW_MODE = "windowMode"
    private const val START_WINDOW_MODE_KEY = "start_windowmode"
    private const val START_WINDOW_MODE_FULL = -2
    private const val WINDOW_MODE_FULL = 1
}
