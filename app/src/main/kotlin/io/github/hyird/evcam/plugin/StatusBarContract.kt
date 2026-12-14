package io.github.hyird.evcam.plugin

import android.content.Context
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import io.github.hyird.evcam.R
import io.github.hyird.evcam.service.status.RecordingUiState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The foreground notification is the cross-process transport. No SystemUI access to app storage. */
internal object StatusBarContract {
    const val APP_PACKAGE = "io.github.hyird.evcam"
    const val NOTIFICATION_ID = 2001
    const val PLUGIN_ID = 132
    const val METRICS_INTERVAL_MS = 15_000L
    private const val ICON_ID = "flag_status_icon_id"
    private const val EXTRA_RECORDING = "io.github.hyird.evcam.recording"
    private const val EXTRA_WANTED = "io.github.hyird.evcam.wanted"
    private const val EXTRA_SUMMARY = "io.github.hyird.evcam.summary"
    private const val EXTRA_NOTICE = "io.github.hyird.evcam.notice"
    private const val EXTRA_POSTED_NS = "io.github.hyird.evcam.posted_ns"

    fun extras(context: Context, state: RecordingUiState, summary: String, hidden: Boolean): Bundle = Bundle().apply {
        val recording = state.camera.recording
        val icon = Icon.createWithResource(context, if (recording) R.drawable.status_bar_icon_on else R.drawable.status_bar_icon_off)
        putBoolean("flag_status_icon_notification", true)
        putInt(ICON_ID, PLUGIN_ID)
        putString("flag_status_icon_describe", "EVCam")
        putParcelable("flag_status_icon_icon", icon)
        putParcelable("flag_status_icon_pressed_icon", icon)
        putBoolean("flag_status_icon_hide", hidden)
        putBoolean("flag_status_icon_is_pick_on", true)
        putInt("flag_status_icon_space_x", 1)
        putInt("flag_status_icon_rank", PLUGIN_ID)
        putBoolean(EXTRA_RECORDING, recording)
        putBoolean(EXTRA_WANTED, state.wanted)
        putString(EXTRA_SUMMARY, summary)
        putString(EXTRA_NOTICE, state.camera.notice)
        putLong(EXTRA_POSTED_NS, SystemClock.elapsedRealtimeNanos())
    }

    fun read(sbn: StatusBarNotification): StatusBarSnapshot? {
        if (sbn.packageName != APP_PACKAGE || sbn.id != NOTIFICATION_ID) return null
        val extras = sbn.notification.extras ?: return null
        if (extras.getInt(ICON_ID) != PLUGIN_ID || !extras.containsKey(EXTRA_RECORDING)) return null
        return StatusBarSnapshot(
            extras.getLong(EXTRA_POSTED_NS), extras.getBoolean(EXTRA_RECORDING),
            extras.getBoolean(EXTRA_WANTED), extras.getString(EXTRA_SUMMARY) ?: return null,
            extras.getString(EXTRA_NOTICE).orEmpty(),
        )
    }
}

internal class StatusBarSnapshot(
    val postedNs: Long,
    val recording: Boolean,
    val wanted: Boolean,
    val summary: String,
    val notice: String,
) {
    fun remainingMs(nowNs: Long): Long =
        (StatusBarContract.METRICS_INTERVAL_MS * 3 - (nowNs - postedNs) / 1_000_000L).coerceAtLeast(0)
}

/** Flyme v1 reports posts, not removals. Actual recording advances the counters on each sample. */
internal class StatusBarFeed(
    private val main: CoroutineDispatcher,
    private val nowNs: () -> Long,
) {
    private var newest: StatusBarSnapshot? = null
    private var render: ((StatusBarSnapshot?) -> Unit)? = null
    private var visibleScope: CoroutineScope? = null
    private var expiry: Job? = null
    private var queued = false
    private var closed = false

    private fun scope(): CoroutineScope = visibleScope
        ?: CoroutineScope(SupervisorJob() + main).also { visibleScope = it }

    /** Flyme can post from a binder thread. Coalesce into a single main turn, without capturing views. */
    @Synchronized
    fun accept(next: StatusBarSnapshot) {
        if (closed || next.postedNs <= (newest?.postedNs ?: 0L)) return
        newest = next
        if (render == null || queued) return
        queued = true
        scope().launch { renderLatest() }
    }

    @Synchronized
    fun observe(listener: ((StatusBarSnapshot?) -> Unit)?) {
        if (closed) return
        visibleScope?.cancel()
        visibleScope = null
        expiry = null
        queued = false
        render = listener
        if (listener != null) renderLatest()
    }

    @Synchronized
    private fun renderLatest() {
        queued = false
        expiry?.cancel()
        expiry = null
        val state = newest
        if (state?.recording == true) {
            val remaining = state.remainingMs(nowNs())
            if (remaining == 0L) {
                render?.invoke(null)
                return
            }
            expiry = scope().launch(start = CoroutineStart.UNDISPATCHED) {
                delay(remaining)
                expire(state)
            }
        }
        render?.invoke(state)
    }

    @Synchronized
    private fun expire(state: StatusBarSnapshot) {
        expiry = null
        if (newest === state) render?.invoke(null)
    }

    @Synchronized
    fun close() {
        observe(null)
        newest = null
        closed = true
    }
}
