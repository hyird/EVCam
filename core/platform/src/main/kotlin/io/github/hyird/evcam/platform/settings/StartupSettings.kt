package io.github.hyird.evcam.platform.settings

import android.content.Context
import io.github.hyird.evcam.platform.log.AppLog

object StartupSettings {
    @Volatile var onAutoStartOnBootChanged: ((Context, Boolean) -> Unit)? = null

    fun isAutoStartOnBoot(context: Context): Boolean =
        SettingsStore.current(context).startup.autoStartOnBoot

    fun setAutoStartOnBoot(context: Context, enabled: Boolean) {
        SettingsStore.update(context, immediateFlush = true) {
            it.copy(startup = it.startup.copy(autoStartOnBoot = enabled))
        }
        AppLog.i("StartupSettings", "autoStartOnBoot=$enabled")
        onAutoStartOnBootChanged?.invoke(context.applicationContext, enabled)
    }

    fun isAutoStartRecording(context: Context): Boolean =
        SettingsStore.current(context).startup.autoStartRecording

    fun setAutoStartRecording(context: Context, enabled: Boolean) {
        SettingsStore.update(context) {
            it.copy(startup = it.startup.copy(autoStartRecording = enabled))
        }
        AppLog.i("StartupSettings", "autoStartRecording=$enabled")
    }

    fun isAutoOptimizeG2d(context: Context): Boolean =
        SettingsStore.current(context).startup.autoOptimizeG2d

    fun setAutoOptimizeG2d(context: Context, enabled: Boolean) {
        SettingsStore.update(context) {
            it.copy(startup = it.startup.copy(autoOptimizeG2d = enabled))
        }
        AppLog.i("StartupSettings", "autoOptimizeG2d=$enabled")
    }
}
