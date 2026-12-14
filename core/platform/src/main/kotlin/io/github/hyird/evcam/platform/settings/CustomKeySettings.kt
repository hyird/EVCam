package io.github.hyird.evcam.platform.settings

import android.content.Context
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.Preferences.CustomKey

object CustomKeySettings {
    const val DEFAULT_BUTTON_PROP_ID = 557872183

    fun isEnabled(context: Context): Boolean = Preferences.open(context).getBoolean(CustomKey.ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        Preferences.open(context).edit().putBoolean(CustomKey.ENABLED, enabled).apply()
        AppLog.i("CustomKeySettings", "enabled=$enabled")
    }

    fun buttonPropId(context: Context): Int =
        Preferences.open(context).getInt(CustomKey.BUTTON_PROPERTY, DEFAULT_BUTTON_PROP_ID)

    fun setButtonPropId(context: Context, propId: Int) {
        Preferences.open(context).edit().putInt(CustomKey.BUTTON_PROPERTY, propId).apply()
        AppLog.i("CustomKeySettings", "buttonPropId=$propId")
    }
}
