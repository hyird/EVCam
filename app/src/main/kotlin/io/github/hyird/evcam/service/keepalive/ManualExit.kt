package io.github.hyird.evcam.service.keepalive

import android.content.Context
import android.provider.Settings
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.SettingsRepository
import io.github.hyird.evcam.platform.settings.SettingsStore

internal object ManualExit {
    fun generation(context: Context): Long =
        SettingsStore.current(context).runtime.manualExitGeneration

    fun isActive(context: Context): Boolean {
        val runtime = SettingsStore.current(context).runtime
        return runtime.manualExitActive && LaunchRules.exitApplies(runtime.manualExitBoot, bootCount(context))
    }

    fun mark(context: Context) {
        val boot = bootCount(context)
        SettingsStore.update(context, immediateFlush = true) { current ->
            current.copy(
                runtime = current.runtime.copy(
                    manualExitActive = true,
                    manualExitBoot = boot,
                    manualExitGeneration = current.runtime.manualExitGeneration + 1L,
                ),
            )
        }
        KeepAliveStarter.setEnabled(context, false)
    }

    fun resume(context: Context) {
        if (!SettingsStore.current(context).runtime.manualExitActive) return
        SettingsStore.update(context, immediateFlush = true) { current ->
            current.copy(runtime = current.runtime.copy(manualExitActive = false))
        }
    }

    fun onBootCompleted(context: Context) {
        val runtime = SettingsStore.current(context).runtime
        if (!runtime.manualExitActive) return
        if (!LaunchRules.exitApplies(runtime.manualExitBoot, bootCount(context), bootCompleted = true)) {
            resume(context)
        }
    }

    fun canRestart(context: Context, requestedGeneration: Long = generation(context)): Boolean =
        accepts(context, requestedGeneration, automatic = true)

    fun accepts(context: Context, requestedGeneration: Long, automatic: Boolean): Boolean = LaunchRules.accepts(
        exited = isActive(context),
        currentGeneration = generation(context),
        requestedGeneration = requestedGeneration,
        automatic = automatic,
        restartEnabled = automatic && SettingsRepository.startupPolicy(context).autoStartOnBoot,
    )

    fun bootCount(context: Context): Int = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, LaunchRules.UNKNOWN_BOOT)
    } catch (error: SecurityException) {
        AppLog.w("ManualExit", "boot counter unavailable", error)
        LaunchRules.UNKNOWN_BOOT
    }
}
