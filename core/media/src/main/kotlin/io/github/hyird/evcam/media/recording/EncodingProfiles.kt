package io.github.hyird.evcam.media.recording

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import io.github.hyird.evcam.domain.camera.RecordingBitrate
import io.github.hyird.evcam.platform.log.AppLog
import kotlin.math.abs
import kotlin.math.ceil

internal class EncodingProfile(
    val codecName: String,
    val hevc: Boolean,
    val hardware: Boolean,
    val width: Int,
    val height: Int,
    val rateHint: Int,
    private val budget: RecordingBitrate,
    private val bitrates: IntRange,
) {
    val bitrate = budget.target(rateHint.toDouble()).coerceIn(bitrates)

    // A stalled mux is not a low frame rate. Ignore small changes from sampling jitter.
    fun adjustedBitrate(current: Int, writtenFps: Double): Int {
        if (writtenFps <= 0) return current
        val next = budget.target(writtenFps).coerceIn(bitrates)
        return if (abs(next - current) >= current * 0.1) next else current
    }
}

/** A codec may accept a lower rate hint, never a smaller surface or a sub-floor target. */
internal class EncodingProfiles(private val width: Int, private val height: Int, fps: Int) {
    private val inputFps = if (fps > 0) fps else 30
    private val profiles = ArrayDeque<EncodingProfile>()

    fun discover(): ArrayDeque<EncodingProfile> {
        val codecs = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        } catch (error: RuntimeException) {
            AppLog.e(TAG, "Cannot enumerate encoders", error)
            return profiles
        }
        for (codec in codecs) {
            if (!codec.isEncoder || codec.isAlias) continue
            for (type in codec.supportedTypes) {
                val hevc = when {
                    type.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) -> true
                    type.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) -> false
                    else -> continue
                }
                try {
                    val caps = codec.getCapabilitiesForType(type)
                    if (MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface !in caps.colorFormats) continue
                    val video = caps.videoCapabilities ?: continue
                    val bitrate = video.bitrateRange
                    add(codec.name, hevc, codec.isHardwareAccelerated, bitrate.lower..bitrate.upper) { w, h ->
                        if (!video.isSizeSupported(w, h)) return@add null
                        val rates = video.getSupportedFrameRatesFor(w, h)
                        ceil(rates.lower).toInt().coerceAtLeast(1)..rates.upper.toInt()
                    }
                } catch (error: RuntimeException) {
                    AppLog.w(TAG, "Cannot query ${codec.name} for $type", error)
                }
            }
        }
        return ranked()
    }

    fun add(name: String, hevc: Boolean, hardware: Boolean, bitrates: IntRange, ratesFor: (Int, Int) -> IntRange?) {
        val rates = ratesFor(width, height) ?: return
        if (rates.isEmpty()) return
        val budget = RecordingBitrate(width, height, hevc)
        val allowed = maxOf(bitrates.first, budget.minimum)..bitrates.last
        if (allowed.isEmpty()) return
        profiles.add(EncodingProfile(name, hevc, hardware, width, height, inputFps.coerceIn(rates), budget, allowed))
    }

    fun ranked(): ArrayDeque<EncodingProfile> {
        profiles.sortWith(compareByDescending<EncodingProfile> { it.hardware }
            .thenByDescending { it.rateHint == inputFps }
            .thenByDescending { it.rateHint }
            // Prefer HEVC on hardware and the less CPU-intensive AVC on software.
            .thenByDescending { it.hevc == it.hardware })
        return profiles
    }

    private companion object { const val TAG = "EncodingProfiles" }
}
