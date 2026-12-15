package io.github.hyird.evcam.media.camera

import kotlin.math.roundToInt

/** Monotonic time. Opening a handle does not prove it will supply any frames. */
internal class InputMonitor {
    private var openedAt = 0L
    private var failures = 0
    private var retryAt = 0L
    private var lastSample = 0L
    private var lastCount = 0L
    var live = false
        private set
    var fps = 0.0
        private set

    fun mayOpen(now: Long) = now >= retryAt

    fun opened(now: Long, latched: Long) {
        openedAt = now
        lastSample = now
        lastCount = latched
        live = false
        fps = 0.0
    }

    fun failed(now: Long) {
        retryAt = now + (500L shl failures.coerceAtMost(5))
        failures++
        live = false
        fps = 0.0
    }

    /** Native has already expired a previously live image. Allow a new HAL time to warm up. */
    fun stalled(now: Long, online: Boolean, latched: Long): Boolean {
        if (!online) return live || now - openedAt >= FIRST_FRAME_TIMEOUT_MS
        live = true
        failures = 0
        val elapsed = now - lastSample
        if (elapsed >= 1_000L) {
            fps = (latched - lastCount) * 1000.0 / elapsed
            lastSample = now
            lastCount = latched
        }
        return false
    }

    fun rateHint(advertised: Int): Int = if (!live) 0 else fps.roundToInt().takeIf { it > 0 } ?: advertised

    companion object {
        const val FIRST_FRAME_TIMEOUT_MS = 8_000L
    }
}
