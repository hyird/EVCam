package io.github.hyird.evcam.service.display

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat

internal class DisplayPowerCoordinator(
    context: Context,
    private val onPower: (Boolean, String) -> Unit,
) {
    private val app = context.applicationContext
    @Volatile private var receiver: BroadcastReceiver? = null

    fun register() {
        if (receiver != null) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SHUTDOWN)
            addAction(DisplayPowerActions.ECARX_DISPLAY_OFF)
            addAction(DisplayPowerActions.ECARX_DISPLAY_ON)
        }
        val registration = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (receiver !== this) return
                val action = intent.action ?: return
                when {
                    DisplayPowerActions.isDisplayOff(action) -> onPower(false, action)
                    DisplayPowerActions.isDisplayOn(action) -> onPower(true, action)
                }
            }
        }
        receiver = registration
        ContextCompat.registerReceiver(app, registration, filter, ContextCompat.RECEIVER_EXPORTED)
    }

    fun unregister() {
        val registration = receiver ?: return
        receiver = null
        app.unregisterReceiver(registration)
    }
}
