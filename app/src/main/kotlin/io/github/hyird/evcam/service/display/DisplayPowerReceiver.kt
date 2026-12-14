package io.github.hyird.evcam.service.display

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.hyird.evcam.service.CameraForegroundService
import io.github.hyird.evcam.service.keepalive.KeepAliveStarter

/** Cold vendor broadcasts only. The live service owns all screen and shutdown transitions. */
class DisplayPowerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (CameraForegroundService.isRunning) return
        val action = intent?.action ?: return
        if (action != DisplayPowerActions.ECARX_DISPLAY_OFF && action != DisplayPowerActions.ECARX_DISPLAY_ON) return
        if (DisplayPowerState.updateFromAction(action) != true) return
        // Use the shared restart gate, don't replay a stale ON when the start intent is delivered.
        KeepAliveStarter.requestStart(context, action)
    }
}
