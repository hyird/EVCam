package io.github.hyird.evcam.service.keepalive

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import io.github.hyird.evcam.platform.log.AppLog
import java.util.concurrent.TimeUnit

object KeepAliveScheduler {
    private const val UNIQUE_WORK_NAME = "keep_alive_backup"

    internal const val GENERATION = "generation"

    fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<KeepAliveWorker>(15, TimeUnit.MINUTES)
            .setInputData(workDataOf(GENERATION to ManualExit.generation(context)))
            .build()
        manager(context)?.enqueueUniquePeriodicWork(UNIQUE_WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    fun cancel(context: Context) {
        manager(context)?.cancelUniqueWork(UNIQUE_WORK_NAME)
    }

    private fun manager(context: Context): WorkManager? = try {
        WorkManager.getInstance(context.applicationContext)
    } catch (error: IllegalStateException) {
        AppLog.e("KeepAliveScheduler", "WorkManager unavailable", error)
        null
    }
}
