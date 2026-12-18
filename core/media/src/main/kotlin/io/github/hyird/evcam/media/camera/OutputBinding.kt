package io.github.hyird.evcam.media.camera

/** A command accepted by the mailbox is not evidence that a window presented a frame. */
internal class OutputBinding<T : Any>(bit: Int, private val apply: (T?) -> Boolean) {
    private val mask = 1L shl bit
    private var connected = false
    private var attached: T? = null
    private var retryAt = 0L
    var desired: T? = null
        private set
    var presented: T? = null
        private set
    val bound get() = attached != null && attached === desired
    val deadlineMs get() = if (connected && attached !== desired) retryAt else Long.MAX_VALUE

    fun bind(connected: Boolean) {
        this.connected = connected
        attached = null
        presented = null
        if (connected) reconcile()
    }

    fun request(target: T?) {
        if (desired === target) return
        desired = target
        presented = null
        if (connected) reconcile()
    }

    fun rebind() {
        presented = null
        if (apply(null)) attached = null
        reconcile()
    }

    private fun reconcile() {
        if (attached != null && attached !== desired) {
            if (!apply(null)) return
            attached = null
        }
        if (attached == null && desired != null && apply(desired)) attached = desired
    }

    fun observe(boundMask: Long, readyMask: Long, now: Long) {
        if (boundMask and mask == 0L) attached = null
        presented = if (bound && readyMask and mask != 0L) attached else null
        if (connected && attached !== desired && now >= retryAt) {
            retryAt = now + 1_000L
            reconcile()
        }
    }
}
