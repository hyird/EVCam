package io.github.hyird.evcam.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Environment
import android.os.storage.StorageManager
import androidx.core.content.ContextCompat
import io.github.hyird.evcam.media.playback.PlaybackCacheMaintainer
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.storage.StorageLocationSettings
import io.github.hyird.evcam.platform.storage.StoragePathHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One live receiver. A removable volume must never start a camera service by itself. */
internal class StorageEvents(
    private val context: Context,
    scope: CoroutineScope,
    onChange: (ejectedRoot: String?) -> Unit,
) : BroadcastReceiver(), AutoCloseable {
    private var registered = false
    private val events = VolumeEvents(
        scope,
        verifyMount = { root -> withContext(Dispatchers.IO) { isWritableUsb(root) } },
        onChange = { root ->
            StoragePathHelper.clearCache()
            onChange(root)
        },
        recover = { PlaybackCacheMaintainer.recover(context) },
        refresh = { PlaybackCacheMaintainer.scheduleRefresh(context) },
    )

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
        AppLog.i(TAG, "media event action=${intent.action} path=${intent.data?.path}")
        events.receive(intent.data?.path, intent.action == Intent.ACTION_MEDIA_MOUNTED)
    }

    private fun isWritableUsb(root: String): Boolean {
        // Match the detector's removable FAT volumes or an explicitly configured mount.
        if (!usbRootPattern.matches(root) && volumeRoot(StorageLocationSettings.customUsbPath(context)) != root) {
            return false
        }
        val manager = context.getSystemService(StorageManager::class.java) ?: return false
        return try {
            // Android provisions the app directory. A different writable drive is not evidence
            // for this broadcast, and scoped storage need not allow writes to the root itself.
            val movies = context.getExternalFilesDirs(Environment.DIRECTORY_MOVIES).firstOrNull { dir ->
                dir != null && volumeRoot(dir.path.substringBefore("/Android/data/")) == root
            } ?: return false
            if (!movies.isDirectory || !movies.canWrite()) return false
            val volume = manager.getStorageVolume(movies) ?: return false
            val ok = volume.isRemovable && !volume.isPrimary && !volume.isEmulated &&
                volume.state == Environment.MEDIA_MOUNTED && volumeRoot(volume.directory?.path) == root
            if (ok) AppLog.i(TAG, "writable USB verified root=$root")
            ok
        } catch (error: SecurityException) {
            AppLog.w(TAG, "USB volume verification denied root=$root", error)
            false
        } catch (error: IllegalArgumentException) {
            // The volume may disappear between the directory and volume lookups.
            AppLog.w(TAG, "USB volume unavailable during verification root=$root", error)
            false
        }
    }

    override fun close() {
        if (!registered) return
        registered = false
        events.close()
        context.unregisterReceiver(this)
    }

    private companion object {
        const val TAG = "StorageEvents"
    }
}
