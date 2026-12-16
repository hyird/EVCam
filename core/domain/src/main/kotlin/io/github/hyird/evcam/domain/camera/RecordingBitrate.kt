package io.github.hyird.evcam.domain.camera

import kotlin.math.roundToLong
import kotlin.math.sqrt

/** 按合成画幅像素数亚线性缩放码率上下限（1280×720 基准 3~12 Mbps，3840×2160 封顶 8~32 Mbps），四路合成一条视频，双编码器共享同一目标。 */
class RecordingBitrate(width: Int, height: Int) {
    init { require(width > 0 && height > 0) }

    private val scale = sqrt((width.toDouble() * height.toDouble()) / BASE_PIXELS)
    val singleCamera = ((BASE_SINGLE_CAMERA * scale / SINGLE_CAMERA_STEP).roundToLong() * SINGLE_CAMERA_STEP)
        .coerceIn(SINGLE_CAMERA_MIN, SINGLE_CAMERA_MAX)
        .toInt()
    val maximum = singleCamera * CAMERA_SLOT_COUNT
    val minimum = singleCamera

    fun supportedRange(hardware: IntRange): IntRange =
        maxOf(minimum, hardware.first)..minOf(maximum, hardware.last)

    companion object {
        private const val BASE_PIXELS = 1280.0 * 720.0
        private const val BASE_SINGLE_CAMERA = 3_000_000.0
        private const val SINGLE_CAMERA_STEP = 50_000L
        private const val SINGLE_CAMERA_MIN = 1_000_000L
        private const val SINGLE_CAMERA_MAX = 8_000_000L
    }
}
