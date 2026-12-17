package io.github.hyird.evcam.platform.settings

import android.content.Context
import io.github.hyird.evcam.platform.log.AppLog

object StartupSettings {
    fun setAutoStartOnBoot(context: Context, enabled: Boolean): SettingsCommit =
        SettingsStore.commit(context) {
            it.copy(startup = it.startup.copy(autoStartOnBoot = enabled))
        }

    fun setAutoStartRecording(context: Context, enabled: Boolean) {
        SettingsStore.update(context) {
            it.copy(startup = it.startup.copy(autoStartRecording = enabled))
        }
        AppLog.i("StartupSettings", "autoStartRecording=$enabled")
    }

    fun setAutoOptimizeG2d(context: Context, enabled: Boolean) {
        SettingsStore.update(context) {
            it.copy(startup = it.startup.copy(autoOptimizeG2d = enabled))
        }
        AppLog.i("StartupSettings", "autoOptimizeG2d=$enabled")
    }
}
