package io.github.hyird.evcam.service.keepalive

import android.os.PowerManager
import io.github.hyird.evcam.platform.settings.SettingsStore
import io.github.hyird.evcam.service.CameraForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** The camera service owns the wake lock, never a broadcast, activity or timer. */
internal class KeepAliveOrchestrator(
    private val service: CameraForegroundService,
    private val scope: CoroutineScope,
    private val displayOn: () -> Boolean,
) : AutoCloseable {
    private var generation = ManualExit.generation(service)
    private var observer: Job? = null
    private val wakeLock = requireNotNull(service.getSystemService(PowerManager::class.java))
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EVCam:CameraService").apply { setReferenceCounted(false) }

    fun start() {
        KeepAliveStarter.serviceStarted(service)
        KeepAliveStatus.recordServiceCreated(service)
        observer = scope.launch {
            SettingsStore.persistence(service).collect { status ->
                // A reopen before the exit confirmation keeps this runtime alive.
                if (!status.runtime.manualExitActive) generation = status.runtime.manualExitGeneration
                refresh()
            }
        }
    }

    fun refresh() {
        val hold = displayOn() && ManualExit.canRestart(service)
        if (hold != wakeLock.isHeld) {
            if (hold) wakeLock.acquire() else wakeLock.release()
        }
    }

    fun handleTaskRemoved() {
        if (ManualExit.canRestart(service, generation)) KeepAliveStarter.scheduleRestart(service, "task_removed")
    }

    override fun close() {
        observer?.cancel()
        if (wakeLock.isHeld) wakeLock.release()
        KeepAliveStatus.recordServiceDestroyed(service)
        if (ManualExit.canRestart(service, generation)) KeepAliveStarter.serviceStopped(service)
    }
}
