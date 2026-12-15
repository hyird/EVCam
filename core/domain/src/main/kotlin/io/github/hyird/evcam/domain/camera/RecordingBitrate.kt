package io.github.hyird.evcam.domain.camera

/** 旧版标准档按单路像素数分配预算。四路合成一条视频，双编码器共享同一目标。 */
class RecordingBitrate(width: Int, height: Int) {
    init { require(width > 0 && height > 0) }

    private val pixels = (width.toLong() * height).coerceIn(BASE_PIXELS, 5 * BASE_PIXELS)
    val singleCamera = (4_000_000L * pixels / BASE_PIXELS).toInt()
    val maximum = singleCamera * CAMERA_SLOT_COUNT

    fun supportedRange(hardware: IntRange): IntRange =
        maxOf(MINIMUM, hardware.first)..minOf(maximum, hardware.last)

    companion object {
        const val MINIMUM = 16_000_000
        private const val BASE_PIXELS = 1280L * 720
    }
}
