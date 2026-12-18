package io.github.hyird.evcam.media.camera

import kotlin.math.roundToInt

internal sealed interface InputChange {
    data object Expired : InputChange
    data object Reconnect : InputChange
    data object FirstFrameTimeout : InputChange
    data class Recovered(val retries: Int, val offlineMs: Long, val observedGapMs: Long?) : InputChange
}

/** Uptime, like the native input deadline. The latch counter survives a change of camera handle. */
internal class InputMonitor {
    private var failures = 0
    private var outageAt = -1L
    private var lastSample = 0L
    private var lastCount = 0L
    private var observed = 0L
    var openedAt = 0L
        private set
    var retryAt = 0L
        private set
    var lastFrameSeenAt = -1L
        private set
    var expiredAt = -1L
        private set
    var confirming = false
        private set
    var live = false
        private set
    var fps = 0.0
        private set

    val deadlineMs: Long get() = when {
        live -> Long.MAX_VALUE // Native owns the input expiration timer.
        confirming -> expiredAt + CONFIRM_MS
        else -> openedAt + FIRST_FRAME_TIMEOUT_MS
    }

    fun mayOpen(now: Long) = now >= retryAt

    fun opened(now: Long, latched: Long) {
        openedAt = now
        lastSample = now
        lastCount = latched
        observed = latched
        live = false
        fps = 0.0
    }

    fun failed(now: Long) {
        if (outageAt < 0) outageAt = now
        retryAt = now + (500L shl failures.coerceAtMost(5))
        failures++
        confirming = false
        live = false
        fps = 0.0
    }

    /** Only a new, still-online latch can establish or restore service. A delayed poll may
     * see both a higher counter and an already expired image in the same snapshot. */
    fun observe(now: Long, online: Boolean, latched: Long): InputChange? {
        val advanced = latched > observed
        observed = latched
        if (!online || (!live && !advanced)) {
            if (live) {
                live = false
                fps = 0.0
                confirming = true
                expiredAt = now
                outageAt = now
                return InputChange.Expired
            }
            if (confirming) {
                // Use the first part of the existing reopen backoff for confirmation.
                // Mailbox wakeups can deliver several polls in the same millisecond.
                if (now < deadlineMs) return null
                failed(expiredAt)
                return InputChange.Reconnect
            }
            if (now < deadlineMs) return null
            failed(now)
            return InputChange.FirstFrameTimeout
        }

        val recovery = if (outageAt >= 0) {
            InputChange.Recovered(failures, now - outageAt, if (lastFrameSeenAt >= 0) now - lastFrameSeenAt else null)
        } else null
        if (confirming) {
            lastSample = now
            lastCount = latched
        }
        if (advanced) lastFrameSeenAt = now
        live = true
        confirming = false
        failures = 0
        outageAt = -1L
        val elapsed = now - lastSample
        if (elapsed >= 1_000L) {
            fps = (latched - lastCount) * 1000.0 / elapsed
            lastSample = now
            lastCount = latched
        }
        return recovery
    }

    fun rateHint(advertised: Int): Int = if (!live) 0 else fps.roundToInt().takeIf { it > 0 } ?: advertised

    companion object {
        const val FIRST_FRAME_TIMEOUT_MS = 8_000L
        private const val CONFIRM_MS = 250L
    }
}

/** One snapshot per control poll. A staggered loss can span several polls and even a reopen. */
internal class InputBatch {
    var liveMask = 0
        private set
    var confirmingMask = 0
        private set
    var recentExpiredMask = 0
        private set

    fun reset() {
        liveMask = 0
        confirmingMask = 0
        recentExpiredMask = 0
    }

    fun include(index: Int, monitor: InputMonitor, now: Long) {
        val bit = 1 shl index
        if (monitor.live) liveMask = liveMask or bit
        if (monitor.confirming) confirmingMask = confirmingMask or bit
        if (monitor.expiredAt >= 0 && now - monitor.expiredAt <= 1_000L) recentExpiredMask = recentExpiredMask or bit
    }

    // Never start from an expired image, or interrupt a healthy writer on one unconfirmed snapshot.
    fun deferDrain(active: Boolean) = active && liveMask == 0 && confirmingMask != 0
}
