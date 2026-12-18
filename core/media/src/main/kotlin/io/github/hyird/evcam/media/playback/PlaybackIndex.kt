package io.github.hyird.evcam.media.playback

import android.content.Context
import android.os.SystemClock
import io.github.hyird.evcam.domain.storage.PlaybackEdit
import io.github.hyird.evcam.domain.storage.PlaybackEditResult
import io.github.hyird.evcam.domain.storage.PlaybackListEntry
import io.github.hyird.evcam.media.playback.PlaybackMaintenance.Refresh
import io.github.hyird.evcam.platform.log.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

enum class PlaybackChange { VIDEOS, PHOTOS }

class PlaybackListing internal constructor(
    val entries: List<PlaybackListEntry>,
    private val current: () -> Boolean,
) {
    val isCurrent: Boolean get() = current()
}

/** All mutations, delta reconciliation, full scans and reads share this serial lane. */
internal class PlaybackIndex(
    private val app: Context,
    private val process: CoroutineScope,
    busy: () -> Boolean,
    private val report: (Exception) -> Unit,
) {
    private val lane = Dispatchers.IO.limitedParallelism(1)
    private val maintenance = PlaybackMaintenance(busy)
    private val pending = PendingSegments()
    private val cache = PlaybackListCache(
        onScan = { maintenance.scanned(SystemClock.elapsedRealtime()) },
        onIndexRead = { refresh(Refresh.INDEX) },
    )
    private val requests = PlaybackRequests(process, lane, 16, ::failed)
    @Volatile private var photoRevision = 0L

    private val events = MutableSharedFlow<PlaybackChange>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val changes = events.asSharedFlow()

    private fun failed(error: Exception) {
        cache.invalidate()
        report(error)
    }

    fun changed(path: String) {
        if (!pending.offer(path)) return
        process.launch(lane) {
            val batch = pending.drain()
            if (storageAttempt(true, ::failed) { cache.segmentsFinalized(app, batch) }) {
                events.tryEmit(PlaybackChange.VIDEOS)
            }
        }
    }

    fun refresh(reason: Refresh) {
        if (!maintenance.requestRefresh(reason, SystemClock.elapsedRealtime())) return
        process.launch(lane) {
            maintenance.beginRefresh(SystemClock.elapsedRealtime()) ?: return@launch
            try {
                if (storageAttempt(true, ::failed) { cache.refresh(app) }) events.tryEmit(PlaybackChange.VIDEOS)
            } finally {
                maintenance.finishRefresh()
            }
        }
    }

    suspend fun load(photos: Boolean, refresh: Boolean): PlaybackListing? = requests.read {
        if (photos) {
            val revision = photoRevision
            PlaybackListing(cache.photos(app)) { revision == photoRevision }
        } else {
            val entries = cache.videos(app, refresh)
            if (!refresh) this.refresh(Refresh.PERIODIC)
            PlaybackListing(entries) { cache.isCurrent(entries) }
        }
    }

    suspend fun edit(edit: PlaybackEdit): PlaybackEditResult = requests.edit {
        val startedMs = SystemClock.elapsedRealtime()
        val result = cache.edit(app, edit)
        val name = edit.target.path.substringAfterLast('/')
        if (edit is PlaybackEdit.Snapshot) {
            if (result == PlaybackEditResult.APPLIED) {
                photoRevision++
                events.tryEmit(PlaybackChange.PHOTOS)
                AppLog.perf("PlaybackIndex", "saveSnapshot", SystemClock.elapsedRealtime() - startedMs,
                    "video=$name posMs=${edit.positionMs}")
            }
        } else {
            events.tryEmit(PlaybackChange.VIDEOS)
        }
        if (result != PlaybackEditResult.APPLIED) AppLog.w("PlaybackIndex", "Video edit failed: $name result=$result")
        result
    }
}
