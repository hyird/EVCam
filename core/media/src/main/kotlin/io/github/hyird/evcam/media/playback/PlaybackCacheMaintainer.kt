package io.github.hyird.evcam.media.playback

import android.content.Context
import android.os.SystemClock
import io.github.hyird.evcam.domain.storage.PlaybackListEntry
import io.github.hyird.evcam.media.jni.NativePlayback
import io.github.hyird.evcam.media.playback.PlaybackMaintenance.Refresh
import io.github.hyird.evcam.platform.concurrent.MediaParallelism
import io.github.hyird.evcam.platform.log.AppLog
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

enum class PlaybackChange { VIDEOS, PHOTOS }

object PlaybackCacheMaintainer {
    private const val TAG = "PlaybackIndex"
    private const val MAX_REQUESTS = 16
    private val maintenance = PlaybackMaintenance()
    private val segments = PendingSegments()
    private val thumbnails = PendingSegments()
    private val capturedThumbnails = ConcurrentHashMap<String, ByteArray>()
    private val cache = PlaybackListCache { maintenance.scanned(SystemClock.elapsedRealtime()) }
    @Volatile private var photoRevision = 0L

    private val changeEvents = MutableSharedFlow<PlaybackChange>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val changes: SharedFlow<PlaybackChange> = changeEvents.asSharedFlow()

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

        fun onNativeSegmentFinalized(path: String) = onNativeSegmentFinalized(path, null)

        fun onNativeSegmentFinalized(path: String, rgba: ByteArray?) {
            latest = File(path)
            if (rgba != null && rgba.isNotEmpty() && capturedThumbnails.size < MAX_REQUESTS) {
                capturedThumbnails[path] = rgba
            }
            if (segments.offer(path)) process.launch(index) {
                val batch = segments.drain()
                if (requests.attempt(false) { cache.segmentsFinalized(app, batch) }) {
                    changeEvents.tryEmit(PlaybackChange.VIDEOS)
                }
            }
            if (thumbnails.offer(path)) process.launch(MediaParallelism.thumbnailIo) {
                // Sidecars are optional; overflow is generated on demand in the grid.
                for (video in thumbnails.drain().paths) {
                    val pixels = capturedThumbnails.remove(video)
                    val updated = if (pixels != null) {
                        requests.attempt(false) { PlaybackImages.saveCapturedThumbnail(app, File(video), pixels) }
                    } else {
                        // Avoid competing with the opening IDR and file setup of the next segment.
                        if (maintenance.recordingActive) delay(2_500L)
                        requests.attempt(null) { PlaybackImages.ensureThumbnail(app, File(video)) } != null
                    }
                    if (updated) changeEvents.tryEmit(PlaybackChange.VIDEOS)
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
            val startedMs = SystemClock.elapsedRealtime()
            try {
                requests.attempt(Unit) {
                    if (NativePlayback.isLoaded) NativePlayback.recover(PlaybackListCache.videoRoots(app))
                }
            } finally {
                val elapsedMs = SystemClock.elapsedRealtime() - startedMs
                if (elapsedMs >= 50L) AppLog.perf(TAG, "recoverRecordings", elapsedMs)
                // A preempted remux released all handles. Discover current volumes
                // again when idle, coalescing with any mount already queued.
                if (maintenance.finishRecovery()) refresh(app, Refresh.RECOVERY) else recover(app)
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
                    changeEvents.tryEmit(PlaybackChange.VIDEOS)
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
        return edit(PlaybackChange.VIDEOS) {
            cache.setLocked(app, file, locked).also { ok ->
                if (ok) AppLog.i(TAG, "Video lock changed: ${file.name} locked=$locked")
                else AppLog.w(TAG, "Video lock failed: ${file.name} locked=$locked")
            }
        }
    }

    suspend fun deleteVideo(context: Context, file: File): Boolean {
        val app = context.applicationContext
        return edit(PlaybackChange.VIDEOS) {
            cache.deleteVideo(app, file).also { ok ->
                if (ok) AppLog.i(TAG, "Video deleted: ${file.name}")
                else AppLog.w(TAG, "Video delete failed: ${file.name}")
            }
        }
    }

    suspend fun saveSnapshot(context: Context, file: File, positionMs: Int): Boolean {
        val app = context.applicationContext
        return edit(PlaybackChange.PHOTOS) {
            val startedMs = SystemClock.elapsedRealtime()
            PlaybackImages.saveSnapshot(app, file, positionMs).also { ok ->
                val elapsedMs = SystemClock.elapsedRealtime() - startedMs
                if (ok) {
                    photoRevision++
                    AppLog.perf(TAG, "saveSnapshot", elapsedMs, "video=${file.name} posMs=$positionMs")
                } else {
                    AppLog.w(TAG, "Snapshot failed: ${file.name} posMs=$positionMs elapsed=${elapsedMs}ms")
                }
            }
        }
    }

    private suspend fun edit(change: PlaybackChange, action: () -> Boolean) =
        requests.edit {
            action().also { if (it) changeEvents.tryEmit(change) }
        }
}
