package io.github.hyird.evcam.media.recording

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import io.github.hyird.evcam.domain.camera.RecordingBitrate
import io.github.hyird.evcam.domain.settings.RecordingCodec
import io.github.hyird.evcam.platform.log.AppLog
import kotlin.math.ceil

internal data class EncodingProfile(
    val codecName: String,
    val hevc: Boolean,
    val hardware: Boolean,
    val dual: Boolean,
    val width: Int,
    val height: Int,
    val rateHint: Int,
    val bitrates: IntRange,
    val cbr: Boolean = false,
) {
    val bitrate get() = bitrates.last
}

/** A codec may accept a lower rate hint, never a smaller surface or a sub-floor target. */
internal class EncodingProfiles(
    private val width: Int,
    private val height: Int,
    fps: Int,
    private val selection: RecordingCodec = RecordingCodec.AUTO,
) {
    private val budget = RecordingBitrate(width, height)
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
                    val instances = try {
                        caps.maxSupportedInstances
                    } catch (_: RuntimeException) {
                        1
                    }
                    val cbr = caps.encoderCapabilities?.isBitrateModeSupported(
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                    ) == true
                    add(codec.name, hevc, codec.isHardwareAccelerated, bitrate.lower..bitrate.upper, instances, cbr) { w, h ->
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

    fun add(
        name: String, hevc: Boolean, hardware: Boolean, bitrates: IntRange,
        instances: Int = 1, cbr: Boolean = false, ratesFor: (Int, Int) -> IntRange?,
    ) {
        if (!selection.accepts(hevc)) return
        val rates = ratesFor(width, height) ?: return
        if (rates.isEmpty()) return
        val allowed = budget.supportedRange(bitrates)
        if (allowed.isEmpty()) return
        profiles.add(EncodingProfile(name, hevc, hardware, hardware && instances >= 2,
            width, height, inputFps.coerceIn(rates), allowed, cbr))
    }

    fun ranked(): ArrayDeque<EncodingProfile> {
        profiles.sortWith(compareByDescending<EncodingProfile> { it.hardware }
            .thenByDescending { it.rateHint == inputFps }
            .thenByDescending { it.rateHint }
            // Prefer HEVC on hardware and the less CPU-intensive AVC on software.
            .thenByDescending { it.hevc == it.hardware }
            .thenByDescending { it.cbr }
            .thenByDescending { it.dual })
        // Start on a single instance for continuous VBR rate control and zero
        // surface switches; keep dual 30-frame GOP mode immediately behind for
        // drivers that fail to emit closed-GOP IDRs on runtime sync requests.
        val candidates = ArrayDeque<EncodingProfile>()
        for (profile in profiles) {
            if (profile.dual) {
                candidates.add(profile.copy(dual = false))
                candidates.add(profile)
            } else {
                candidates.add(profile)
            }
        }
        return candidates
    }

    private companion object { const val TAG = "EncodingProfiles" }
}
