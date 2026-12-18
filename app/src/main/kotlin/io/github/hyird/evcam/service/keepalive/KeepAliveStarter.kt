package io.github.hyird.evcam.service.keepalive

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import androidx.core.content.ContextCompat
import io.github.hyird.evcam.evcam
import io.github.hyird.evcam.service.CameraForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Main looper only. A running camera service needs neither polling nor a second foreground service. */
internal object KeepAliveStarter {
    internal val process = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gate = RestartGate()
    private var pending: Job? = null
    private var enabled: Boolean? = null
    private var scheduledGeneration: Long? = null
    var listening = false
        private set
    private val wake = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (listening) requestStart(context, intent.action ?: return)
        }
    }

    fun observe(context: Context) {
        val app = context.applicationContext
        process.launch {
            val settings = app.evcam.settings
            settings.initialize()
            settings.persistence.collect {
                val generation = ManualExit.generation(app)
                setEnabled(app, ManualExit.canRestart(app, generation), generation)
            }
        }
    }

    private fun setEnabled(context: Context, value: Boolean, generation: Long) {
        if (enabled == value && (!value || scheduledGeneration == generation)) return
        enabled = value
        scheduledGeneration = if (value) generation else null
        if (value) KeepAliveScheduler.schedule(context, generation) else {
            cancelPending()
            KeepAliveScheduler.cancel(context)
        }
        listen(context, value && !CameraForegroundService.isRunning)
    }

    fun serviceStarted(context: Context) {
        cancelPending()
        listen(context, false)
    }

    fun serviceStopped(context: Context) {
        listen(context, true)
        scheduleRestart(context, "service_destroyed")
    }

    private fun listen(context: Context, needed: Boolean) {
        if (listening == needed) return
        val app = context.applicationContext
        if (needed) {
            val filter = IntentFilter(Intent.ACTION_SCREEN_ON).apply {
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_TIME_TICK)
            }
            ContextCompat.registerReceiver(app, wake, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        } else app.unregisterReceiver(wake)
        listening = needed
    }

    private fun cancelPending() {
        pending?.cancel()
        pending = null
        gate.reset()
    }

    fun scheduleRestart(context: Context, reason: String) {
        if (pending != null) return
        val app = context.applicationContext
        val generation = ManualExit.generation(app)
        pending = process.launch {
            delay(1_000)
            pending = null
            if (ManualExit.canRestart(app, generation)) requestStart(app, reason)
        }
    }

    fun requestStart(context: Context, reason: String, preferActivity: Boolean = false) {
        if (CameraForegroundService.isRunning || !ManualExit.canRestart(context)) return
        if (!gate.admit(SystemClock.elapsedRealtime(), preferActivity)) return
        StartupLaunchCoordinator.start(context, reason, preferActivity)
    }
}
