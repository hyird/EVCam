package io.github.hyird.evcam.media.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class RecordingProtocolTest {
    @Test fun stalledMuxUsesTheReportedStorageOperationNotTheEncoderQueue() {
        val range = 2_000_000..4_000_000
        val metrics = RecordingMetrics(
            requestedFrames = 150, renderedFrames = 150, writtenSamples = 0, droppedFrames = 0,
            segmentIndex = 0, bytesWritten = 0, bitrate = range.last, dequeuedSamples = 30,
        )
        fun timeout(code: Int) = RecordingProgress(0, range).update(
            5_000, metrics.copy(muxStage = RecordingStage.fromCode(code)),
        )
        assertEquals(RecordingStage.WRITE, timeout(6))
        assertEquals(RecordingStage.SYNC, timeout(8))
        assertEquals(RecordingStage.PUBLISH, timeout(9))
        assertEquals(RecordingStage.CODEC, timeout(10)) // Waiting for encoder drain, not disk IO.
    }

    @Test fun aRetiredDestinationOrInvalidReplyCannotQuarantineCurrentStorage() {
        val retired = RecordingStage.fromCode(11)
        assertEquals(RecordingStage.PREVIOUS_DESTINATION, retired)
        assertFalse(retired.storage)
        for (code in listOf(-1, Int.MAX_VALUE)) {
            val result = RecordingStage.fromCode(code)
            assertEquals(RecordingStage.CONFIGURATION, result)
            assertFalse(result.storage)
        }
    }
}
