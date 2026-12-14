package io.github.hyird.evcam.domain.camera

import kotlin.math.roundToInt

/** One encoded mosaic. Neither the number of live cameras nor preview FPS multiplies the budget. */
class RecordingBitrate(width: Int, height: Int, hevc: Boolean) {
    private val base = if (hevc) 2_800_000 else 4_000_000
    private val at30Fps = base.toDouble() * width * height / (1280 * 720)
    val minimum = (maxOf(base.toDouble(), at30Fps) / 2).roundToInt()

    fun target(fps: Double): Int = (at30Fps * fps / 30).roundToInt().coerceAtLeast(minimum)
}
