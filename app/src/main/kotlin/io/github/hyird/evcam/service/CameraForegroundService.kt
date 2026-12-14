package io.github.hyird.evcam.service

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import androidx.annotation.MainThread
import io.github.hyird.evcam.domain.camera.CameraCommand
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.service.keepalive.ManualExit
import io.github.hyird.evcam.service.status.ServiceStatusReporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

class CameraForegroundService : Service() {
    companion object {
        // Same-process UI commands must not start another service after teardown. Workers only read isRunning.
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
            // A background camera launch may lose its while-in-use exemption between request and delivery.
            if (error !is SecurityException && error !is IllegalStateException) throw error
            AppLog.w("CameraService", "Android rejected camera foreground promotion", error)
            return null
        }
        return CameraServiceRuntime(this, scope, status).also {
            runtime = it
            active = it
            it.start()
        }
    }

    override fun onBind(intent: Intent?): IBinder? =
        if (ManualExit.isActive(this)) null else ensureStarted()?.let(::LocalBinder)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!CameraServiceCommands.acceptStart(this, intent)) {
            if (runtime == null || ManualExit.isActive(this)) stopSelfResult(startId)
            return if (runtime != null && ManualExit.canRestart(this)) START_STICKY else START_NOT_STICKY
        }
        val coldStart = runtime == null
        val target = ensureStarted() ?: run {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (intent?.action != null) CameraServiceCommands.decode(intent)?.let { target.execute(it, coldStart) }
        return if (ManualExit.canRestart(this)) START_STICKY else START_NOT_STICKY
    }

    // stopSelf alone leaves a bound service alive until the last overlay disconnects.
    internal fun shutdown() {
        release()
        stopSelf()
    }

    private fun release() {
        val previous = runtime ?: return
        if (active === previous) active = null
        runtime = null
        previous.close()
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
