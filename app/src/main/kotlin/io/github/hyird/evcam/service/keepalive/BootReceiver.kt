package io.github.hyird.evcam.service.keepalive

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.SettingsStore
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, QUICKBOOT_POWERON, HTC_QUICKBOOT_POWERON -> Unit
            else -> return
        }
        val app = context.applicationContext
        val pending = goAsync()
        KeepAliveStarter.process.launch {
            try {
                val allowed = withTimeoutOrNull(8_000L) {
                    SettingsStore.initialize(app)
                    action != Intent.ACTION_BOOT_COMPLETED || ManualExit.onBootCompleted(app)
                }
                if (allowed == null) AppLog.w("BootReceiver", "Timed out waiting for settings; skipping $action")
                if (allowed == true) KeepAliveStarter.requestStart(app, action, preferActivity = true)
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        private const val QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
        private const val HTC_QUICKBOOT_POWERON = "com.htc.intent.action.QUICKBOOT_POWERON"
    }
}
