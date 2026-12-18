package io.github.hyird.evcam

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.work.Configuration
import io.github.hyird.evcam.media.camera.MediaResources
import io.github.hyird.evcam.media.playback.PlaybackRepository
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.SettingsOwner
import io.github.hyird.evcam.platform.settings.SettingsStore
import io.github.hyird.evcam.service.keepalive.KeepAliveStarter
import io.github.hyird.evcam.update.UpdateCoordinator

internal val Context.evcam get() = applicationContext as EVCamApplication

class EVCamApplication : Application(), Configuration.Provider, SettingsOwner {
    override val settings by lazy { SettingsStore(this) }
    internal val media by lazy { MediaResources(PlaybackRepository(this)) }
    internal val updates = UpdateCoordinator()

    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        KeepAliveStarter.observe(this)
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setMinimumLoggingLevel(Log.INFO)
            .build()
}
