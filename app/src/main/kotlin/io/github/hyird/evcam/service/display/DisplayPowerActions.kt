package io.github.hyird.evcam.service.display

import android.content.Intent

object DisplayPowerActions {
    const val ECARX_DISPLAY_OFF = "ecarx.intent.action.DISPLAY_OFF"
    const val ECARX_DISPLAY_ON = "ecarx.intent.action.DISPLAY_ON"

    fun isDisplayOff(action: String?): Boolean {
        return action == Intent.ACTION_SCREEN_OFF || action == ECARX_DISPLAY_OFF || isPreStrRelease(action)
    }

    fun isDisplayOn(action: String?): Boolean {
        return action == Intent.ACTION_SCREEN_ON || action == ECARX_DISPLAY_ON
    }

    fun isPreStrRelease(action: String?): Boolean {
        return action == Intent.ACTION_SHUTDOWN
    }
}
