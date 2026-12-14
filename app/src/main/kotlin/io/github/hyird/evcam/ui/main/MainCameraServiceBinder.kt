package io.github.hyird.evcam.ui.main

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.service.CameraForegroundService
import io.github.hyird.evcam.service.CameraServiceCommands
import io.github.hyird.evcam.service.CameraServiceUiApi

internal class MainCameraServiceBinder(
    private val activity: Context,
    private val onServiceChanged: (CameraServiceUiApi?) -> Unit,
) {
    // Only callbacks for this exact registration can change the visible activity's session.
    private var connection: ServiceConnection? = null

    fun startAndBind() {
        if (connection != null) return
        CameraServiceCommands.start(activity)
        val request = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (connection !== this) return
                onServiceChanged((binder as CameraForegroundService.LocalBinder).uiApi())
            }

            override fun onServiceDisconnected(name: ComponentName) {
                // Android keeps this registration and reconnects it when the service returns.
                if (connection === this) onServiceChanged(null)
            }

            override fun onBindingDied(name: ComponentName) {
                if (connection !== this) return
                unbind()
                startAndBind()
            }

            override fun onNullBinding(name: ComponentName) {
                if (connection === this) unbind()
            }
        }
        connection = request
        val intent = Intent(activity, CameraForegroundService::class.java)
        if (!activity.bindService(intent, request, Context.BIND_AUTO_CREATE)) {
            AppLog.w("MainActivity", "camera service binding failed")
            unbind()
        }
    }

    fun unbind() {
        val request = connection ?: return
        connection = null
        onServiceChanged(null)
        activity.unbindService(request)
    }
}
