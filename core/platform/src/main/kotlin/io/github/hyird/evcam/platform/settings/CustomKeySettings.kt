package io.github.hyird.evcam.platform.settings

import android.content.Context
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.log.AppLog

object CustomKeySettings {
    const val DEFAULT_BUTTON_PROP_ID = SettingsSnapshot.DEFAULT_BUTTON_PROP_ID

    fun isEnabled(context: Context): Boolean =
        SettingsStore.current(context).customKey.enabled

    fun setEnabled(context: Context, enabled: Boolean) {
        SettingsStore.update(context) {
            it.copy(customKey = it.customKey.copy(enabled = enabled))
        }
        AppLog.i("CustomKeySettings", "enabled=$enabled")
    }

    fun buttonPropId(context: Context): Int =
        SettingsStore.current(context).customKey.buttonPropId

    fun setButtonPropId(context: Context, propId: Int) {
        SettingsStore.update(context) {
            it.copy(customKey = it.customKey.copy(buttonPropId = propId))
        }
        AppLog.i("CustomKeySettings", "buttonPropId=$propId")
    }

    fun configure(context: Context, enabled: Boolean, propId: Int) {
        SettingsStore.update(context) {
            it.copy(customKey = SettingsSnapshot.CustomKey(enabled = enabled, buttonPropId = propId))
        }
        AppLog.i("CustomKeySettings", "enabled=$enabled buttonPropId=$propId")
    }
}
