package io.github.hyird.evcam.service.keepalive

import android.os.PowerManager
import io.github.hyird.evcam.platform.settings.SettingsRepository
import io.github.hyird.evcam.service.CameraForegroundService

/** The camera service owns the wake lock, never a broadcast, activity or timer. */
internal class KeepAliveOrchestrator(
    private val service: CameraForegroundService,
    private val displayOn: () -> Boolean,
) : AutoCloseable {
    private val generation = ManualExit.generation(service)
    private val wakeLock = requireNotNull(service.getSystemService(PowerManager::class.java))
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EVCam:CameraService").apply { setReferenceCounted(false) }

    fun start() {
        KeepAliveStarter.serviceStarted(service)
        KeepAliveStatus.recordServiceCreated(service)
        refresh()
    }

    fun refresh() {
        val enabled = SettingsRepository.startupPolicy(service).autoStartOnBoot
        KeepAliveStarter.setEnabled(service, enabled)
        val hold = enabled && displayOn()
        if (hold != wakeLock.isHeld) {
            if (hold) wakeLock.acquire() else wakeLock.release()
        }
    }

    fun handleTaskRemoved() {
        if (ManualExit.canRestart(service, generation)) KeepAliveStarter.scheduleRestart(service, "task_removed")
    }

    override fun close() {
        if (wakeLock.isHeld) wakeLock.release()
        KeepAliveStatus.recordServiceDestroyed(service)
        if (ManualExit.canRestart(service, generation)) KeepAliveStarter.serviceStopped(service)
    }
}
