package io.github.hyird.evcam.media.playback

import android.content.Context
import android.content.Intent
import io.github.hyird.evcam.platform.log.AppLog

object PlaybackCacheEvents {
    const val ACTION_CHANGED = "io.github.hyird.evcam.action.PLAYBACK_CACHE_CHANGED"
    const val EXTRA_REASON = "reason"
    const val EXTRA_PATH = "path"
    const val SNAPSHOT = "snapshot"

    fun notifyChanged(context: Context, reason: String, path: String? = null) {
        val appContext = context.applicationContext
        val intent = Intent(ACTION_CHANGED)
            .setPackage(appContext.packageName)
            .putExtra(EXTRA_REASON, reason)
        if (!path.isNullOrBlank()) intent.putExtra(EXTRA_PATH, path)
        try {
            appContext.sendBroadcast(intent)
        } catch (error: RuntimeException) {
            // The edit has committed; delivery failure must not turn it into a failed edit.
            AppLog.w("PlaybackIndex", "Cannot announce $reason", error)
        }
    }
}
