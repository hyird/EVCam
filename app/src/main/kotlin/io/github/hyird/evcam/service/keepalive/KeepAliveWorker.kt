package io.github.hyird.evcam.service.keepalive

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import io.github.hyird.evcam.service.CameraForegroundService
import io.github.hyird.evcam.service.CameraServiceCommands

class KeepAliveWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val context = applicationContext
        val generation = inputData.getLong(KeepAliveScheduler.GENERATION, -1L)
        if (isStopped || !ManualExit.canRestart(context, generation)) return Result.success()
        KeepAliveStatus.recordWorker(context)
        if (CameraForegroundService.isRunning) return Result.success()
        KeepAliveStatus.recordTrigger(context, "worker", "periodic")
        if (!StartupLaunchCoordinator.hasBootPermissions(context)) return Result.success()

        return runCatching {
            CameraServiceCommands.startAutomatically(context, generation)
            Result.success()
        }.getOrElse { error ->
            // A background restriction is not lifted by an immediate retry.
            if (error is SecurityException || error is IllegalStateException) Result.success() else throw error
        }
    }
}
