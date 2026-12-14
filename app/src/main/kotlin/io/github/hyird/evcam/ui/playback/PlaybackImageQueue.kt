package io.github.hyird.evcam.ui.playback

/** Only main owns the queue. Each decode occupies a slot until main accepts its result. */
internal class PlaybackImageQueue<K : Any, V : Any>(
    private val parallelism: Int,
    private val launch: (K) -> Unit,
) {
    private val waiting = LinkedHashMap<K, MutableSet<(V?) -> Unit>>()
    private val running = mutableSetOf<K>()
    private val pausedResults = LinkedHashMap<K, V?>()
    private var priority: K? = null
    private var started = false
    private var closed = false

    fun request(key: K, preview: Boolean, show: (V?) -> Unit): (() -> Unit)? {
        if (closed) return null
        // The grid normally has only visible holders and RecyclerView's short prefetch window.
        if (key !in waiting && waiting.size >= 64) {
            val oldest = waiting.keys.first { it != priority && it !in running }
            waiting.remove(oldest)
        }
        val recipients = waiting.getOrPut(key) { mutableSetOf() }
        recipients.add(show)
        if (preview) priority = key
        dispatch()
        return {
            if (waiting[key] === recipients && recipients.remove(show) && recipients.isEmpty()) {
                waiting.remove(key)
                if (key == priority) priority = null
            }
        }
    }

    fun finish(key: K, value: V?) {
        if (key !in running) return
        if (!started) {
            pausedResults[key] = value
            return
        }
        deliver(key, value)
        dispatch()
    }

    private fun deliver(key: K, value: V?) {
        running.remove(key)
        if (key == priority) priority = null
        waiting.remove(key)?.let { recipients ->
            recipients.forEach { it(value) }
            recipients.clear()
        }
    }

    fun start() {
        started = true
        for ((key, value) in pausedResults) deliver(key, value)
        pausedResults.clear()
        dispatch()
    }

    fun stop() { started = false }

    fun close() {
        closed = true
        waiting.clear()
        priority = null
        running.clear()
        pausedResults.clear()
    }

    private fun dispatch() {
        while (started && running.size < parallelism) {
            val next = priority?.takeUnless { it in running } ?: waiting.keys.firstOrNull { it !in running } ?: return
            running.add(next)
            launch(next)
        }
    }
}
