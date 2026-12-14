package io.github.hyird.evcam.plugin

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.hyird.evcam.service.CameraServiceCommands

class StatusBarPluginReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (action != ACTION_TOGGLE_RECORDING) return

        Log.i(TAG, "plugin command received action=$action")
        try {
            CameraServiceCommands.toggleRecording(context)
        } catch (error: RuntimeException) {
            Log.e(TAG, "start service from plugin broadcast failed", error)
        }
    }

    companion object {
        private const val TAG = "StatusBarReceiver"
        const val ACTION_TOGGLE_RECORDING = "io.github.hyird.evcam.action.PLUGIN_TOGGLE_RECORDING"
    }
}
