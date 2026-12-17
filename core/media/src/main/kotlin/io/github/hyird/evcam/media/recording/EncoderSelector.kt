package io.github.hyird.evcam.media.recording

import io.github.hyird.evcam.media.camera.EncoderFailureCause
import io.github.hyird.evcam.media.camera.EncoderRecovery
import io.github.hyird.evcam.media.camera.RecordingNotice

/** Device evidence persists across sessions; the candidate queue belongs to a single request. */
internal class EncoderSelector(private val history: EncoderHistory) {
    private var candidates = ArrayDeque<EncodingProfile>()
    val selected get() = candidates.firstOrNull()
    fun reset() = candidates.clear()
    fun discovered(profiles: ArrayDeque<EncodingProfile>) { candidates = history.filter(profiles) }

    fun failure(cause: EncoderFailureCause, fault: RecordingStage, overloaded: Boolean = false): RecordingNotice.EncoderFailure? {
        if (!overloaded && fault != RecordingStage.CODEC && fault != RecordingStage.KEYFRAME && fault != RecordingStage.DRAIN) return null
        val failed = candidates.removeFirst()
        val alternate = candidates.firstOrNull()
        val sameCodec = alternate != null && alternate.codecName == failed.codecName && alternate.hevc == failed.hevc
        if (failed.dual) history.rejectDual(failed)
        else if (fault == RecordingStage.KEYFRAME) history.preferDual(failed)
        else if (cause == EncoderFailureCause.START_FAILED && sameCodec && alternate.dual) candidates.removeFirst()
        val recovery = when {
            failed.dual && sameCodec && !alternate.dual -> EncoderRecovery.SINGLE
            candidates.isNotEmpty() -> EncoderRecovery.SWITCH
            else -> EncoderRecovery.EXHAUSTED
        }
        return RecordingNotice.EncoderFailure(cause, recovery)
    }
}
