package io.github.hyird.evcam.media.camera

// Sensor durations are rounded to nanoseconds, e.g. 33,333,334 ns is nominally 30 fps.
internal fun sensorCeiling(minFrameNs: Long): Int =
    if (minFrameNs > 0) ((1_000_000_000L + minFrameNs / 2) / minFrameNs).toInt() else Int.MAX_VALUE

/** Keep an advertised AE range, never invent a fixed FPS. Zero duration means the HAL supplied no cap. */
internal inline fun <T> fastestRange(
    ranges: Array<out T>, ceiling: Int, lower: (T) -> Int, upper: (T) -> Int,
): T? {
    var best: T? = null
    var fastest = 0
    var floor = 0
    var limit = Int.MAX_VALUE
    for (range in ranges) {
        val low = lower(range)
        val high = upper(range)
        val rate = minOf(ceiling, high)
        if (low > rate || rate <= 0) continue
        if (rate > fastest || rate == fastest && (low > floor || low == floor && high < limit)) {
            best = range
            fastest = rate
            floor = low
            limit = high
        }
    }
    return best
}
