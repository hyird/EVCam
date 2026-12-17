package io.github.hyird.evcam.media.camera

internal data class CapturePlan(
    val cameraId: String,
    val width: Int,
    val height: Int,
    val format: CaptureFormat,
    val minFps: Int,
    val maxFps: Int,
    val rateHint: Int,
)

/** null means unsupported at the requested size. A duration of zero means supported but uncapped. */
internal inline fun <T> capturePlans(
    cameraId: String,
    width: Int,
    height: Int,
    ranges: Array<out T>?,
    lower: (T) -> Int,
    upper: (T) -> Int,
    timedOut: CaptureFormat?,
    minFrameNs: (CaptureFormat) -> Long?,
): List<CapturePlan> = buildList(CaptureFormat.entries.size) {
    for (format in CaptureFormat.entries) {
        val ceiling = sensorCeiling(minFrameNs(format) ?: continue)
        val fps = ranges?.let { fastestRange(it, ceiling, lower, upper) }
        val min = if (fps == null) 0 else lower(fps)
        val max = if (fps == null) 0 else upper(fps)
        val hint = minOf(ceiling, if (fps == null) Int.MAX_VALUE else max)
        add(CapturePlan(cameraId, width, height, format, min, max, if (hint == Int.MAX_VALUE) 0 else hint))
    }
    // Prefer the fastest usable format. A successful open without a first frame
    // is stronger evidence than the advertised rate; try the other format first.
    if (size > 1) sortWith(
        compareBy<CapturePlan> { it.format == timedOut }
            .thenByDescending { it.rateHint }
            .thenByDescending { it.minFps },
    )
}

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
