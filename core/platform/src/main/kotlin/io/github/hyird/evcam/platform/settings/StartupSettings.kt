package io.github.hyird.evcam.platform.settings

import android.content.Context
import io.github.hyird.evcam.platform.settings.Preferences.Startup

object StartupSettings {
    fun isAutoStartOnBoot(context: Context): Boolean = Preferences.open(context).getBoolean(Startup.ON_BOOT, true)

    fun setAutoStartOnBoot(context: Context, enabled: Boolean) {
        Preferences.open(context).edit().putBoolean(Startup.ON_BOOT, enabled).apply()
    }

    fun isAutoStartRecording(context: Context): Boolean = Preferences.open(context).getBoolean(Startup.RECORD, false)

    fun setAutoStartRecording(context: Context, enabled: Boolean) {
        Preferences.open(context).edit().putBoolean(Startup.RECORD, enabled).apply()
    }
}
