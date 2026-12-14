package io.github.hyird.evcam.ui.playback

import android.content.Context
import io.github.hyird.evcam.media.playback.PlaybackCacheMaintainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal class PlaybackContentLoader(
    context: Context,
    private val scope: CoroutineScope,
    private val adapter: VideoPlaybackAdapter,
    private val playbackMode: () -> PlaybackMode,
    private val onGroupsLoaded: (PlaybackRows?) -> Unit,
) {
    private val app = context.applicationContext
    private val loads = PlaybackLoads(::loadRows)
    private var read: Job? = null
    private var listing: PlaybackCacheMaintainer.Listing? = null
    private var displayed: PlaybackRows? = null
    private val started = MutableStateFlow(false)
    val images = PlaybackThumbnailLoader(context, scope)

    fun start() {
        started.value = true
        images.start()
        loadVideos()
    }

    fun stop() {
        started.value = false
        images.stop()
        loads.cancel()
        read?.cancel()
        read = null
    }

    fun shutdown() {
        stop()
        images.close()
    }

    fun cacheChanged() {
        if (listing?.isCurrent != true) loadVideos()
    }

    fun loadVideos(refresh: Boolean = false) {
        if (started.value) loads.request(playbackMode(), refresh)
    }

    private fun loadRows(request: PlaybackLoads.Request) {
        val photos = request.mode == PlaybackMode.PHOTO
        val previous = displayed
        read = scope.launch {
            val result = PlaybackCacheMaintainer.load(app, photos, request.refresh)
            val rows = when {
                result == null || !result.isCurrent -> null
                previous?.entries === result.entries -> previous
                else -> withContext(Dispatchers.Default) {
                    if (previous != null && previous.entries == result.entries) previous
                    else PlaybackRows(result.entries, photos)
                }
            }
            if (!loads.finish(request, stale = result?.isCurrent == false)) return@launch
            read = null
            listing = result
            if (rows != null) {
                displayed = rows
                adapter.replaceAll(rows, request.refresh)
            }
            onGroupsLoaded(rows)
        }
    }

    fun setLocked(file: File, locked: Boolean, onComplete: (Boolean) -> Unit) = edit(onComplete) {
        PlaybackCacheMaintainer.setLocked(app, file, locked)
    }

    fun delete(file: File, onComplete: (Boolean) -> Unit) = edit(onComplete) {
        PlaybackCacheMaintainer.deleteVideo(app, file)
    }

    fun saveSnapshot(file: File, positionMs: Int, onComplete: (Boolean) -> Unit) = edit(onComplete) {
        PlaybackCacheMaintainer.saveSnapshot(app, file, positionMs)
    }

    private fun edit(onComplete: (Boolean) -> Unit, submit: suspend () -> Boolean) {
        if (!scope.isActive) return
        // Submit before returning from the click, even inside a nested main dispatch.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val success = submit()
            started.first { it }
            onComplete(success)
        }
    }
}
