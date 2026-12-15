package io.github.hyird.evcam.media.playback

import android.content.Context
import android.os.SystemClock
import io.github.hyird.evcam.domain.storage.PlaybackListEntry
import io.github.hyird.evcam.media.jni.NativePlayback
import io.github.hyird.evcam.media.playback.PlaybackMaintenance.Refresh
import io.github.hyird.evcam.platform.concurrent.MediaParallelism
import io.github.hyird.evcam.platform.log.AppLog
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

object PlaybackCacheMaintainer {
    private const val TAG = "PlaybackIndex"
    private const val MAX_REQUESTS = 16
    private val maintenance = PlaybackMaintenance()
    private val segments = PendingSegments()
    private val thumbnails = PendingSegments()
    private val cache = PlaybackListCache { maintenance.scanned(SystemClock.elapsedRealtime()) }
    @Volatile private var photoRevision = 0L

    // Recovery and sidecar decoding never occupy the index owner.
    private val process = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("Playback"))
    private val index = Dispatchers.IO.limitedParallelism(1)
    private val recovery = Dispatchers.IO.limitedParallelism(1)
    private val requests = PlaybackRequests(process, index, MAX_REQUESTS) { error ->
        AppLog.w(TAG, "Playback storage operation failed", error)
    }

    /** Kept by the writer until EOS. The codec callback only posts, never touches storage. */
    internal class SegmentListener(context: Context) {
        private val app = context.applicationContext
        @Volatile var latest: File? = null
            private set

        fun onNativeSegmentFinalized(path: String) {
            latest = File(path)
            if (segments.offer(path)) process.launch(index) {
                val batch = segments.drain()
                if (requests.attempt(false) { cache.segmentsFinalized(app, batch) }) {
                    PlaybackCacheEvents.notifyChanged(app, "segment_finalized", batch.paths.singleOrNull())
                }
            }
            if (thumbnails.offer(path)) process.launch(MediaParallelism.thumbnailIo) {
                // Sidecars are optional; overflow is generated on demand in the grid.
                for (video in thumbnails.drain().paths) {
                    requests.attempt(null) { PlaybackImages.ensureThumbnail(app, File(video)) }
                }
            }
        }
    }

    internal fun setRecordingActive(active: Boolean) {
        maintenance.recordingActive = active
    }

    /** Recovery can remux an entire recording. It never occupies the index or camera lane. */
    fun recover(context: Context) {
        val app = context.applicationContext
        if (!maintenance.requestRecovery()) return
        process.launch(recovery) {
            maintenance.beginRecovery()
            try {
                requests.attempt(Unit) {
                    if (NativePlayback.isLoaded) NativePlayback.recover(PlaybackListCache.videoRoots(app))
                }
            } finally {
                maintenance.finishRecovery()
                refresh(app, Refresh.RECOVERY)
            }
        }
    }

    fun scheduleRefresh(context: Context) = refresh(context.applicationContext, Refresh.PERIODIC)

    private fun refresh(app: Context, reason: Refresh) {
        if (!maintenance.requestRefresh(reason, SystemClock.elapsedRealtime())) return
        process.launch(index) {
            val requested = maintenance.beginRefresh(SystemClock.elapsedRealtime()) ?: return@launch
            try {
                if (requests.attempt(false) { cache.refresh(app) }) {
                    PlaybackCacheEvents.notifyChanged(app, if (requested == Refresh.RECOVERY) "recovery" else "refresh")
                }
            } finally {
                maintenance.finishRefresh()
            }
        }
    }

    class Listing internal constructor(val entries: List<PlaybackListEntry>, private val photosAt: Long?) {
        val isCurrent: Boolean get() = if (photosAt != null) photosAt == photoRevision else cache.isCurrent(entries)
    }

    suspend fun load(context: Context, photos: Boolean, refresh: Boolean): Listing? {
        val app = context.applicationContext
        return requests.read {
            if (photos) Listing(cache.photos(app), photoRevision)
            else {
                val entries = cache.videos(app, refresh)
                if (!refresh) scheduleRefresh(app)
                Listing(entries, null)
            }
        }
    }

    suspend fun setLocked(context: Context, file: File, locked: Boolean): Boolean {
        val app = context.applicationContext
        return edit(app, "lock", file) { cache.setLocked(app, file, locked) }
    }

    suspend fun deleteVideo(context: Context, file: File): Boolean {
        val app = context.applicationContext
        return edit(app, "delete", file) { cache.deleteVideo(app, file) }
    }

    suspend fun saveSnapshot(context: Context, file: File, positionMs: Int): Boolean {
        val app = context.applicationContext
        return edit(app, PlaybackCacheEvents.SNAPSHOT, file) {
            PlaybackImages.saveSnapshot(app, file, positionMs).also { if (it) photoRevision++ }
        }
    }

    private suspend fun edit(app: Context, reason: String, file: File, action: () -> Boolean) =
        requests.edit {
            action().also { if (it) PlaybackCacheEvents.notifyChanged(app, reason, file.absolutePath) }
        }
}
