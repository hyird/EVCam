package io.github.hyird.evcam.media.recording

import io.github.hyird.evcam.media.camera.EncoderFailureCause
import io.github.hyird.evcam.media.camera.EncoderRecovery
import org.junit.Assert.*
import org.junit.Test

class EncoderSelectorTest {
    private val single = EncodingProfile("hw", true, true, false, 1280, 720, 30, 3_000_000..12_000_000)
    private val dual = single.copy(dual = true)

    @Test fun onlyEncoderEvidenceCanReorderOrRejectDualCandidates() {
        val history = EncoderHistory()
        val selector = EncoderSelector(history)
        fun discover() = selector.discovered(ArrayDeque(listOf(single, dual)))
        discover()
        val failure = EncoderFailureCause.STALLED
        selector.failure(failure, RecordingStage.KEYFRAME)
        discover()
        assertEquals(dual, selector.selected)
        for (stage in listOf(RecordingStage.PRESENT, RecordingStage.CAPTURE, RecordingStage.CONFIGURATION,
            RecordingStage.WRITE, RecordingStage.PREVIOUS_DESTINATION)) {
            assertNull(selector.failure(failure, stage))
            assertEquals(dual, selector.selected)
        }
        discover()
        assertEquals(dual, selector.selected)
        assertEquals(EncoderRecovery.SINGLE, selector.failure(failure, RecordingStage.CODEC)?.recovery)
        discover()
        assertEquals(single, selector.selected)
        assertEquals(EncoderRecovery.EXHAUSTED, selector.failure(failure, RecordingStage.KEYFRAME)?.recovery)
    }
}
