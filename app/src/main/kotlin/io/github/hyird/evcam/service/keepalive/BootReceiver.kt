package io.github.hyird.evcam.service.keepalive

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                ManualExit.onBootCompleted(context)
                KeepAliveStarter.setEnabled(context, ManualExit.canRestart(context))
            }
            Intent.ACTION_MY_PACKAGE_REPLACED, QUICKBOOT_POWERON, HTC_QUICKBOOT_POWERON -> Unit
            else -> return
        }
        KeepAliveStarter.requestStart(context, action, preferActivity = true)
    }

    private companion object {
        private const val QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
        private const val HTC_QUICKBOOT_POWERON = "com.htc.intent.action.QUICKBOOT_POWERON"
    }
}
