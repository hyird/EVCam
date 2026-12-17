package io.github.hyird.evcam.ui.playback

import android.content.Context
import io.github.hyird.evcam.domain.storage.PlaybackEdit
import io.github.hyird.evcam.domain.storage.PlaybackEditResult
import io.github.hyird.evcam.media.playback.PlaybackCacheMaintainer
import io.github.hyird.evcam.media.playback.PlaybackChange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class PlaybackContentLoader(
    context: Context,
    private val scope: CoroutineScope,
    private val screen: PlaybackScreen,
) {
    private val app = context.applicationContext
    private val loads = PlaybackLoads(::loadRows)
    private var read: Job? = null
    private var listing: PlaybackCacheMaintainer.Listing? = null
    private var changes: Job? = null

    fun start() {
        changes = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            PlaybackCacheMaintainer.changes.collect { change ->
                val mode = screen.state.value.mode
                if ((change == PlaybackChange.PHOTOS) == (mode == PlaybackMode.PHOTO) && listing?.isCurrent != true) {
                    loads.request(mode, refresh = false)
                }
            }
        }
        val state = screen.state.value
        loads.request(state.mode, state.refreshing)
    }

    fun stop() {
        changes?.cancel()
        changes = null
        loads.cancel()
        read?.cancel()
        read = null
    }

    fun switchMode(mode: PlaybackMode) {
        if (screen.state.value.mode == mode) return
        screen.switchMode(mode)
        listing = null
        loads.request(mode, refresh = false)
    }

    fun refresh() {
        screen.refresh()
        loads.request(screen.state.value.mode, refresh = true)
    }

    private fun loadRows(request: PlaybackLoads.Request) {
        val photos = request.mode == PlaybackMode.PHOTO
        val previous = screen.state.value.rows?.takeUnless { request.refresh }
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
            screen.loaded(request.mode, rows)
        }
    }

    fun submit(edit: PlaybackEdit?) {
        if (edit == null || !scope.isActive) return
        // Accepted writes belong to the process. Only the result belongs to this screen.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = PlaybackCacheMaintainer.edit(app, edit)
            screen.finished(edit, result)
            if (changes == null) return@launch
            val mode = screen.state.value.mode
            if (edit is PlaybackEdit.Snapshot && result != PlaybackEditResult.APPLIED && mode == PlaybackMode.NORMAL) {
                loads.request(mode, refresh = true)
            } else if (listing?.isCurrent != true) {
                loads.request(mode, refresh = false)
            }
        }
    }
}
