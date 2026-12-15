package io.github.hyird.evcam.domain.camera

/** 按合成画幅像素数亚线性缩放预算并封顶于 24 Mbps，四路合成一条视频，双编码器共享同一目标。 */
class RecordingBitrate(width: Int, height: Int) {
    init { require(width > 0 && height > 0) }

    private val pixels = (width.toLong() * height).coerceIn(BASE_PIXELS, 5 * BASE_PIXELS)
    val singleCamera = (4_000_000L + 750_000L * (pixels - BASE_PIXELS) / BASE_PIXELS)
        .coerceAtMost(SINGLE_CAMERA_MAX)
        .toInt()
    val maximum = singleCamera * CAMERA_SLOT_COUNT

    fun supportedRange(hardware: IntRange): IntRange =
        maxOf(MINIMUM, hardware.first)..minOf(maximum, hardware.last)

    companion object {
        const val MINIMUM = 16_000_000
        private const val SINGLE_CAMERA_MAX = 6_000_000L
        private const val BASE_PIXELS = 1280L * 720
    }
}
