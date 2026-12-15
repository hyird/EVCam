package io.github.hyird.evcam.service

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import androidx.annotation.MainThread
import io.github.hyird.evcam.domain.camera.CameraCommand
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.service.keepalive.KeepAliveStatus
import io.github.hyird.evcam.service.keepalive.ManualExit
import io.github.hyird.evcam.service.status.ServiceStatusReporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

class CameraForegroundService : Service() {
    companion object {
        @Volatile private var active: CameraServiceRuntime? = null
        val isRunning: Boolean get() = active != null

        @MainThread internal fun deliver(command: CameraCommand): Boolean {
            val target = active ?: return false
            target.execute(command)
            return true
        }
    }

    class LocalBinder internal constructor(private val runtime: CameraServiceRuntime) : Binder() {
        fun uiApi(): CameraServiceUiApi = runtime
        fun blindSpotApi(): BlindSpotPreviewServiceApi = runtime
    }

    private var runtime: CameraServiceRuntime? = null

    private fun ensureStarted(): CameraServiceRuntime? {
        runtime?.let { return it }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val status = ServiceStatusReporter(this, scope)
        try {
            status.startForeground()
        } catch (error: RuntimeException) {
            scope.cancel()
            if (error !is SecurityException && error !is IllegalStateException) throw error
            AppLog.w("CameraService", "Android rejected camera foreground promotion", error)
            return null
        }
        return CameraServiceRuntime(this, scope, status).also {
            runtime = it
            active = it
            it.start()
            AppLog.i("CameraService", "service runtime started")
        }
    }

    override fun onBind(intent: Intent?): IBinder? =
        if (ManualExit.isActive(this)) null else ensureStarted()?.let(::LocalBinder)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (CameraServiceCommands.isExternalKeepAlive(intent)) {
            KeepAliveStatus.recordTrigger(this, "lifectl", CameraServiceCommands.ACTION_KEEP_ALIVE)
        }
        if (!CameraServiceCommands.acceptStart(this, intent)) {
            AppLog.i("CameraService", "start rejected action=${intent?.action} manualExit=${ManualExit.isActive(this)}")
            if (runtime == null) {
                // Promote and immediately detach if an external startForegroundService woke an exited app.
                val tempScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                val tempStatus = ServiceStatusReporter(this, tempScope)
                try {
                    tempStatus.startForeground()
                } catch (error: RuntimeException) {
                    AppLog.w("CameraService", "temporary foreground promotion failed", error)
                }
                tempStatus.close()
                tempScope.cancel()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelfResult(startId)
            } else if (ManualExit.isActive(this)) {
                shutdown()
            }
            return if (runtime != null && ManualExit.canRestart(this)) START_STICKY else START_NOT_STICKY
        }
        val coldStart = runtime == null
        val target = ensureStarted() ?: run {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (intent?.action != null) {
            CameraServiceCommands.decode(intent)?.let {
                AppLog.i("CameraService", "command=$it coldStart=$coldStart")
                target.execute(it, coldStart)
            }
        }
        return if (ManualExit.canRestart(this)) START_STICKY else START_NOT_STICKY
    }

    internal fun shutdown() {
        release()
        stopSelf()
    }

    private fun release() {
        val previous = runtime ?: return
        if (active === previous) active = null
        runtime = null
        previous.close()
        AppLog.i("CameraService", "service runtime stopped")
    }

    override fun onDestroy() {
        release()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        runtime?.handleTaskRemoved()
        super.onTaskRemoved(rootIntent)
    }
}
