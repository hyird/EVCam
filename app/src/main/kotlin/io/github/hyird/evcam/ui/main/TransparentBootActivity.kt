package io.github.hyird.evcam.ui.main

import android.app.Activity
import android.os.Build
import android.os.Bundle
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.service.CameraServiceCommands
import io.github.hyird.evcam.service.keepalive.StartupLaunchCoordinator

class TransparentBootActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(this)
        runCatching {
            val generation = intent.getLongExtra(StartupLaunchCoordinator.EXTRA_GENERATION, -1L)
            CameraServiceCommands.startAutomatically(this, generation)
        }.onFailure { error -> AppLog.e("TransparentBootActivity", "start camera service failed", error) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        }
        finish()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
