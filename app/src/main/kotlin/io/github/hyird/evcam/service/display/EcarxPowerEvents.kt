package io.github.hyird.evcam.service.display

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Binder notifications may arrive during a read. Invalidate it at ingress, not when IO becomes
 * free. Jobs are started outside the lock because Main.immediate may run policy synchronously.
 */
internal class EcarxPowerEvents(
    private val scope: CoroutineScope,
    private val queries: CoroutineDispatcher,
    initiallyOn: Boolean,
    private val readState: () -> Int?,
    private val onChange: (Boolean, String) -> Unit,
) {
    private var closed = false
    private var owner: Any? = null
    private var revision = 0L
    private var on = initiallyOn
    private var wake: Job? = null
    private var off: Job? = null

    @Synchronized fun connect(listener: Any?): Long? {
        if (closed) return null
        invalidate()
        owner = listener
        return if (listener == null) null else revision
    }

    @Synchronized fun owns(listener: Any): Boolean = owner === listener

    @Synchronized fun disconnect(listener: Any) {
        if (owner === listener) connect(null)
    }

    @Synchronized fun close() {
        connect(null)
        closed = true
    }

    // Even SCREEN_ON while already on supersedes a pending OFF or an older query.
    @Synchronized fun broadcast(powerOn: Boolean) {
        invalidate()
        on = powerOn
    }

    private fun invalidate() {
        revision++
        wake?.cancel()
        wake = null
        off?.cancel()
        off = null
    }

    fun query(ticket: Long) {
        synchronized(this) { if (ticket != revision) return }
        val state = readState() ?: return
        synchronized(this) {
            if (ticket != revision) return
            accept(state, "query:connected")
        }?.start()
    }

    fun callback(listener: Any, state: Int) {
        synchronized(this) {
            if (owner !== listener) return
            accept(state, "callback")
        }?.start()
    }

    private fun accept(state: Int, source: String): Job? {
        when (state) {
            POWER_ALL_ON -> {
                revision++
                off?.cancel()
                off = null
                if (on || wake != null) return null
                return scope.launch(start = CoroutineStart.LAZY) {
                    synchronized(this@EcarxPowerEvents) {
                        if (wake !== coroutineContext.job) return@launch
                        wake = null
                        on = true
                    }
                    onChange(true, "ecarx_display_power:$source:state=$state")
                }.also { wake = it }
            }
            POWER_ALL_OFF, BACKLIGHT_OFF_TOUCH_ON -> {
                revision++
                // Repeated OFF notifications must not push the debounce deadline out forever.
                if ((!on && wake == null) || off != null) return null
                return scope.launch(start = CoroutineStart.LAZY) {
                    delay(OFF_DEBOUNCE_MS)
                    val confirmed = withContext(queries) { readState() }
                    synchronized(this@EcarxPowerEvents) {
                        if (off !== coroutineContext.job) return@launch
                        off = null
                        // Only a still-live OFF indication can stand in for a failed read.
                        if (confirmed != null && confirmed != POWER_ALL_OFF && confirmed != BACKLIGHT_OFF_TOUCH_ON) return@launch
                        on = false
                    }
                    onChange(false, "ecarx_display_power:$source:state=$state")
                }.also { off = it }
            }
            else -> return null
        }
    }

    private companion object {
        const val POWER_ALL_OFF = 0
        const val BACKLIGHT_OFF_TOUCH_ON = 1
        const val POWER_ALL_ON = 2
        const val OFF_DEBOUNCE_MS = 800L
    }
}
