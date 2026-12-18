package io.github.hyird.evcam.media.playback

import android.content.Context
import android.os.SystemClock
import io.github.hyird.evcam.domain.storage.PlaybackEdit
import io.github.hyird.evcam.domain.storage.PlaybackEditResult
import io.github.hyird.evcam.domain.storage.PlaybackIdentity
import io.github.hyird.evcam.media.jni.NativePlayback
import io.github.hyird.evcam.media.playback.PlaybackMaintenance.Refresh
import io.github.hyird.evcam.platform.concurrent.MediaParallelism
import io.github.hyird.evcam.platform.log.AppLog
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharedFlow
import java.io.File

/** Owned by the application. Accepted edits and publication work outlive any one service or screen. */
class PlaybackRepository(context: Context) {
    private val app = context.applicationContext
    private val process = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("Playback"))
    private val recovery = RecoveryCoordinator(process, ::recoverFiles, ::afterRecovery, ::report)
    private val index = PlaybackIndex(app, process, { recovery.busy }, ::report)
    private val thumbnails = ThumbnailScheduler(
        process, MediaParallelism.thumbnailIo,
        recording = { recovery.recordingActive },
        lookup = { PlaybackImages.video(app, it) },
        generate = PlaybackImages::generateThumbnail,
        published = index::changed,
        report = ::report,
    )

    val changes: SharedFlow<PlaybackChange> get() = index.changes

    fun setRecordingActive(active: Boolean) {
        recovery.recordingActive = active
    }

    // The writer only hands off owned payloads; neither volume lookup nor JPEG I/O runs here.
    internal fun segmentFinalized(path: String, rgba: ByteArray?, identity: PlaybackIdentity? = null) {
        index.changed(path)
        thumbnails.offer(ThumbnailTask(path, identity, rgba))
    }

    fun recover() = recovery.request()
    fun scheduleRefresh() = index.refresh(Refresh.PERIODIC)
    suspend fun load(photos: Boolean, refresh: Boolean): PlaybackListing? = index.load(photos, refresh)
    suspend fun edit(edit: PlaybackEdit): PlaybackEditResult = index.edit(edit)
    suspend fun ensureThumbnail(video: PlaybackIdentity): File? = thumbnails.ensure(video)

    private fun recoverFiles() {
        if (!NativePlayback.isLoaded) return
        val startedMs = SystemClock.elapsedRealtime()
        try {
            NativePlayback.recover(PlaybackListCache.videoRoots(app))
        } finally {
            val elapsedMs = SystemClock.elapsedRealtime() - startedMs
            if (elapsedMs >= 50L) AppLog.perf("Playback", "recoverRecordings", elapsedMs)
        }
    }

    private fun afterRecovery() {
        index.refresh(Refresh.RECOVERY)
    }

    private fun report(error: Exception) {
        AppLog.w("Playback", "Playback storage operation failed", error)
    }
}
