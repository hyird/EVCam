package io.github.hyird.evcam

import android.app.Application
import android.util.Log
import androidx.work.Configuration
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.StartupSettings
import io.github.hyird.evcam.service.keepalive.KeepAliveStarter
import io.github.hyird.evcam.service.keepalive.ManualExit

class EVCamApplication : Application(), Configuration.Provider {
    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        StartupSettings.onAutoStartOnBootChanged = { ctx, _ ->
            KeepAliveStarter.setEnabled(ctx, ManualExit.canRestart(ctx))
        }
        KeepAliveStarter.setEnabled(this, ManualExit.canRestart(this))
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setMinimumLoggingLevel(Log.INFO)
            .build()
}
