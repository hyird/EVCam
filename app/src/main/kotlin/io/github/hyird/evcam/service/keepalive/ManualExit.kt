package io.github.hyird.evcam.service.keepalive

import android.content.Context
import android.provider.Settings
import android.widget.Toast
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.SettingsCommit
import io.github.hyird.evcam.platform.settings.SettingsStore
import kotlinx.coroutines.launch

internal object ManualExit {
    fun generation(context: Context): Long =
        SettingsStore.persistence(context).value.runtime.manualExitGeneration

    fun isActive(context: Context): Boolean {
        val runtime = SettingsStore.persistence(context).value.runtime
        return runtime.manualExitActive && LaunchRules.exitApplies(runtime.manualExitBoot, bootCount(context))
    }

    fun mark(context: Context, stop: () -> Unit) {
        val app = context.applicationContext
        val boot = bootCount(app)
        val commit = SettingsStore.commit(app) { current ->
            current.copy(
                runtime = current.runtime.copy(
                    manualExitActive = true,
                    manualExitBoot = boot,
                    manualExitGeneration = current.runtime.manualExitGeneration + 1L,
                ),
            )
        }
        KeepAliveStarter.process.launch {
            val result = commit.await()
            // A foreground reopen or a second exit owns the service now.
            if (!isCurrent(app, commit)) return@launch
            if (result.isFailure) {
                Toast.makeText(app, "退出状态保存失败，进程重启后可能自动启动", Toast.LENGTH_LONG).show()
            }
            stop()
        }
    }

    fun resume(context: Context) {
        val app = context.applicationContext
        if (!SettingsStore.current(app).runtime.manualExitActive) return
        val commit = clear(app)
        KeepAliveStarter.process.launch {
            if (commit.await().isFailure && isCurrent(app, commit)) {
                Toast.makeText(app, "启动状态保存失败，后台恢复已停用", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun clear(context: Context): SettingsCommit = SettingsStore.commit(context) { current ->
        current.copy(runtime = current.runtime.copy(manualExitActive = false))
    }

    private fun isCurrent(context: Context, commit: SettingsCommit): Boolean =
        LaunchRules.sameExit(commit.runtime, SettingsStore.persistence(context).value.runtime)

    suspend fun onBootCompleted(context: Context): Boolean {
        val status = SettingsStore.persistence(context).value
        if (!status.runtime.manualExitActive) return true
        // The broadcast may follow a manual exit, even on cars without a readable boot counter.
        if (status.exitFromThisProcess ||
            LaunchRules.exitApplies(status.runtime.manualExitBoot, bootCount(context), bootCompleted = true)
        ) return false
        val commit = clear(context)
        return commit.await().isSuccess && isCurrent(context, commit)
    }

    fun canRestart(context: Context, requestedGeneration: Long = generation(context)): Boolean =
        accepts(context, requestedGeneration, automatic = true)

    fun accepts(context: Context, requestedGeneration: Long, automatic: Boolean): Boolean {
        val status = SettingsStore.persistence(context).value
        val runtime = status.runtime
        return LaunchRules.accepts(
            exited = runtime.manualExitActive && LaunchRules.exitApplies(runtime.manualExitBoot, bootCount(context)),
            currentGeneration = runtime.manualExitGeneration,
            requestedGeneration = requestedGeneration,
            automatic = automatic,
            restartEnabled = status.restartEnabled,
        )
    }

    fun bootCount(context: Context): Int = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, LaunchRules.UNKNOWN_BOOT)
    } catch (error: SecurityException) {
        AppLog.w("ManualExit", "boot counter unavailable", error)
        LaunchRules.UNKNOWN_BOOT
    }
}
