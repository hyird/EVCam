package io.github.hyird.evcam.ui.playback

/** Main-thread state: at most one scan and one replacement, never a queue of refresh taps. */
internal class PlaybackLoads(private val launch: (Request) -> Unit) {
    class Request(val mode: PlaybackMode, val refresh: Boolean)

    private var active: Request? = null
    private var pending: Request? = null

    fun request(mode: PlaybackMode, refresh: Boolean) {
        val running = active
        if (running == null) {
            start(Request(mode, refresh))
            return
        }
        // A cache event may join an explicit refresh, but must never downgrade one.
        if (pending?.mode != mode) pending = null
        if (running.mode == mode && (running.refresh || !refresh)) return
        if (pending == null || (refresh && pending?.refresh == false)) pending = Request(mode, refresh)
    }

    /** A mutation committed between scan and UI dispatch. Read its result, not the old list. */
    fun finish(request: Request, stale: Boolean): Boolean {
        if (active !== request) return false
        active = null
        val next = pending
        pending = null
        if (next != null) start(next)
        else if (stale) start(Request(request.mode, refresh = false))
        else return true
        return false
    }

    fun cancel() {
        active = null
        pending = null
    }

    private fun start(request: Request) {
        active = request
        launch(request)
    }
}
