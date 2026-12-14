package io.github.hyird.evcam.service.keepalive

import android.content.Context
import android.provider.Settings
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.SettingsRepository

internal object ManualExit {
    private const val PREFS = "manual_exit"
    private const val EXIT_BOOT = "boot"
    private const val GENERATION = "generation"

    fun generation(context: Context): Long = prefs(context).getLong(GENERATION, 0L)

    fun isActive(context: Context): Boolean {
        val p = prefs(context)
        return p.contains(EXIT_BOOT) && LaunchRules.exitApplies(p.getInt(EXIT_BOOT, LaunchRules.UNKNOWN_BOOT), bootCount(context))
    }

    // apply() publishes the boot marker and generation together before stopSelf. Android
    // flushes pending preference writes at lifecycle boundaries without a main-thread commit.
    fun mark(context: Context) {
        prefs(context).edit().putInt(EXIT_BOOT, bootCount(context)).putLong(GENERATION, generation(context) + 1).apply()
        KeepAliveStarter.setEnabled(context, false)
    }

    fun resume(context: Context) {
        val p = prefs(context)
        if (p.contains(EXIT_BOOT)) p.edit().remove(EXIT_BOOT).apply()
    }

    fun onBootCompleted(context: Context) {
        val p = prefs(context)
        if (!p.contains(EXIT_BOOT)) return
        val exitBoot = p.getInt(EXIT_BOOT, LaunchRules.UNKNOWN_BOOT)
        if (!LaunchRules.exitApplies(exitBoot, bootCount(context), bootCompleted = true)) resume(context)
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

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun bootCount(context: Context): Int = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, LaunchRules.UNKNOWN_BOOT)
    } catch (error: SecurityException) {
        AppLog.w("ManualExit", "boot counter unavailable", error)
        LaunchRules.UNKNOWN_BOOT
    }
}
