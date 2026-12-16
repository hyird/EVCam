#include "codec_lane.h"

#include "gop_order.h"
#include "segment_writer.h"
#include "storage/recovery_index.h"

#include <algorithm>
#include <new>
#include <utility>

namespace evcam::writer {
namespace {
constexpr int kColorFormatSurface = 0x7f000789;
constexpr int kBitrateModeVbr = 1;
constexpr int kBitrateModeCbr = 2;
}  // namespace

CodecLane::~CodecLane() {
    // Startup rollback: preserve the error that prevented the session starting.
    if (started_) AMediaCodec_stop(codec_.get());
}

bool CodecLane::start(const RecordingConfig& config) {
    const char* mime = config.hevc ? kHevc : kAvc;
    const char* codecLabel = config.codecName.empty() ? "default" : config.codecName.c_str();
    auto createCodec = [&] {
        codec_.reset(config.codecName.empty() ? AMediaCodec_createEncoderByType(mime) :
                                                AMediaCodec_createCodecByName(config.codecName.c_str()));
        return static_cast<bool>(codec_);
    };
    auto configure = [&](bool cbr) {
        Format format(AMediaFormat_new());
        if (!format) {
            setError("Cannot create %s encoder (%s) media format", mime, config.codecName.c_str());
            return false;
        }
        AMediaFormat_setString(format.get(), AMEDIAFORMAT_KEY_MIME, mime);
        AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_WIDTH, config.width);
        AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_HEIGHT, config.height);
        AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_BIT_RATE, config.bitrate);
        AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_BITRATE_MODE,
                              cbr ? kBitrateModeCbr : kBitrateModeVbr);
        // This is a rate-control hint, not a cadence. EGL supplies the actual input timestamps.
        AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_FRAME_RATE, config.rateHint);
        // Request realtime VPU clock DVFS and scheduling priority (ignored by unsupported codecs).
        AMediaFormat_setInt32(format.get(), "priority", 0);
        AMediaFormat_setInt32(format.get(), "operating-rate", config.rateHint);
        if (!cbr) {
            // Prevent VBR from dropping to ultra-low QP on sensor noise and spiking IDR size after idle stops.
            AMediaFormat_setInt32(format.get(), "video-qp-min", 16);
        }
        AMediaFormat_setInt32(format.get(), AMEDIAFORMAT_KEY_COLOR_FORMAT, kColorFormatSurface);
        AMediaFormat_setFloat(format.get(), AMEDIAFORMAT_KEY_I_FRAME_INTERVAL,
                              GopOrder::intervalSeconds(config.codecName, config.rateHint));
        AMediaFormat_setInt32(format.get(), "max-bframes", 0);
        return checkMedia(AMediaCodec_configure(codec_.get(), format.get(), nullptr, nullptr,
                                                AMEDIACODEC_CONFIGURE_FLAG_ENCODE),
                          "AMediaCodec_configure");
    };

    if (!createCodec()) {
        setError("Cannot create %s encoder (%s)", mime, config.codecName.c_str());
        return false;
    }
    bool effectiveCbr = config.cbr;
    if (!configure(effectiveCbr)) {
        if (!effectiveCbr) return false;
        logWarn("CBR configure failed for %s (%s); falling back to VBR", codecLabel, mime);
        if (!createCodec()) {
            setError("Cannot recreate %s encoder (%s) for VBR fallback", mime, config.codecName.c_str());
            return false;
        }
        effectiveCbr = false;
        if (!configure(false)) return false;
    }

    ANativeWindow* window = nullptr;
    const auto status = AMediaCodec_createInputSurface(codec_.get(), &window);
    surface_.reset(window);
    if (!surface_ || status != AMEDIA_OK) {
        setError("AMediaCodec_createInputSurface failed: %d", status);
        return false;
    }
    if (!checkMedia(AMediaCodec_start(codec_.get()), "AMediaCodec_start")) return false;
    started_ = true;
    Format inputFormat(AMediaCodec_getInputFormat(codec_.get()));
    const int32_t winFmt = ANativeWindow_getFormat(surface_.get());
    const char* inStr = inputFormat ? AMediaFormat_toString(inputFormat.get()) : nullptr;
    logInfo("Encoder started: codec=%s mime=%s cbr=%d surfaceFormat=0x%x inputFormat=%s",
            codecLabel, mime, effectiveCbr ? 1 : 0, winFmt, inStr ? inStr : "(null)");
    return true;
}

bool CodecLane::stop() {
    started_ = false;
    return checkMedia(AMediaCodec_stop(codec_.get()), "AMediaCodec_stop");
}

void CodecLane::release() {
    queue_.clear();
    surface_.reset();
    codec_.reset();
}

media_status_t CodecLane::setParameters(AMediaFormat* request) {
    return AMediaCodec_setParameters(codec_.get(), request);
}

bool CodecLane::signalEos() {
    return checkMedia(AMediaCodec_signalEndOfInputStream(codec_.get()), "AMediaCodec_signalEndOfInputStream");
}

bool CodecLane::copySample(std::size_t slot, const AMediaCodecBufferInfo& info) {
    if (info.presentationTimeUs < 0 || info.size < 0 ||
        static_cast<std::size_t>(info.size) > index::kMaxSample ||
        (info.flags & AMEDIACODEC_BUFFER_FLAG_PARTIAL_FRAME)) {
        setError("Invalid or incomplete video output sample");
        return false;
    }
    std::size_t capacity = 0;
    const auto* data = AMediaCodec_getOutputBuffer(codec_.get(), slot, &capacity);
    const auto size = static_cast<std::size_t>(info.size);
    // NDK through API 35: offset and getOutputBuffer's out_size are invalid.
    // The pointer starts at the sample and dequeueOutputBuffer supplies its size.
    if (__builtin_available(android 36, *)) {
        if (size > capacity) {
            setError("Invalid video output buffer size");
            return false;
        }
    }
    if (!data) {
        setError("Invalid video output buffer");
        return false;
    }
    try {
        if (queue_.pushSample(data, size, info.presentationTimeUs, info.flags)) return true;
        setError("Encoder sample queue overflow");
    } catch (const std::bad_alloc&) {
        setError("Cannot retain %d bytes of encoded video", info.size);
    }
    return false;
}

// Block at most once, then reclaim all ready hardware buffers before doing I/O.
bool CodecLane::poll(int64_t waitUs, std::atomic<int64_t>& dequeued, QueuePeaks& peaks) {
    while (!codecEos_ && queue_.writable()) {
        AMediaCodecBufferInfo info{};
        const auto index = AMediaCodec_dequeueOutputBuffer(codec_.get(), &info, waitUs);
        waitUs = 0;
        if (index == AMEDIACODEC_INFO_TRY_AGAIN_LATER ||
            index == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) return true;
        if (index == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
            Format next(AMediaCodec_getOutputFormat(codec_.get()));
            if (!next) {
                setError("AMediaCodec_getOutputFormat returned null");
                return false;
            }
            if (!queue_.pushFormat(std::move(next))) {
                setError("Encoder format queue overflow");
                return false;
            }
            continue;
        }
        if (index < 0) {
            setError("AMediaCodec_dequeueOutputBuffer failed: %zd", index);
            return false;
        }
        const bool sample = info.size != 0 && !(info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG);
        const bool copied = !sample || copySample(index, info);
        const auto status = AMediaCodec_releaseOutputBuffer(codec_.get(), index, false);
        if (!copied || !checkMedia(status, "AMediaCodec_releaseOutputBuffer")) return false;
        if (sample) {
            ++dequeued;
            peaks.depth = std::max(peaks.depth, queue_.size());
            peaks.bytes = std::max(peaks.bytes, queue_.bufferedBytes());
        }
        if (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) {
            codecEos_ = true;
            if (!queue_.pushEos(info.presentationTimeUs, info.flags)) {
                setError("Encoder EOS queue overflow");
                return false;
            }
        }
    }
    return true;
}

}  // namespace evcam::writer
