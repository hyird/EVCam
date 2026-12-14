package io.github.hyird.evcam.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import io.github.hyird.evcam.media.playback.PlaybackCacheMaintainer
import io.github.hyird.evcam.platform.storage.StoragePathHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One live receiver. A removable volume must never start a camera service by itself. */
internal class StorageEvents(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onChange: (ejectedRoot: String?) -> Unit,
) : BroadcastReceiver(), AutoCloseable {
    private var registered = false
    private var mounted = false
    private var refresh: Job? = null

    fun start() {
        val filter = IntentFilter(Intent.ACTION_MEDIA_MOUNTED).apply {
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        ContextCompat.registerReceiver(context, this, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        registered = true
        StoragePathHelper.clearCache()
        PlaybackCacheMaintainer.recover(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (!registered) return
        StoragePathHelper.clearCache()
        if (intent.action == Intent.ACTION_MEDIA_MOUNTED) mounted = true
        else intent.data?.path?.let(onChange)
        // Eject must not wait for debounce. Only a mount can lift the USB backoff.
        refresh?.cancel()
        refresh = scope.launch {
            delay(350)
            if (mounted) {
                StoragePathHelper.clearCache()
                onChange(null)
                PlaybackCacheMaintainer.recover(context)
            } else PlaybackCacheMaintainer.scheduleRefresh(context)
            mounted = false
        }
    }

    override fun close() {
        registered = false
        refresh?.cancel()
        context.unregisterReceiver(this)
    }
}
