package io.github.hyird.evcam.platform.settings

import android.content.Context
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.log.AppLog

object CustomKeySettings {
    const val DEFAULT_BUTTON_PROP_ID = SettingsSnapshot.DEFAULT_BUTTON_PROP_ID

    fun configure(context: Context, enabled: Boolean, propId: Int) {
        SettingsStore.update(context) {
            it.copy(customKey = SettingsSnapshot.CustomKey(enabled = enabled, buttonPropId = propId))
        }
        AppLog.i("CustomKeySettings", "enabled=$enabled buttonPropId=$propId")
    }
}
