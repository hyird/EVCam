package io.github.hyird.evcam.media.recording

/** Order matches recording_health.h. Only a terminal fault or a sustained stall changes policy. */
internal enum class RecordingStage {
    NONE, CAPTURE, PRESENT, CODEC, KEYFRAME, PREPARE, WRITE, INDEX, SYNC, PUBLISH, DRAIN, PREVIOUS_DESTINATION;

    val storage: Boolean get() = this >= PREPARE && this <= PUBLISH
}

internal data class RecordingMetrics(
    val requestedFrames: Long,
    val renderedFrames: Long,
    val writtenSamples: Long,
    val droppedFrames: Long,
    val segmentIndex: Int,
    val bytesWritten: Long,
    val bitrate: Int,
    val dequeuedSamples: Long = writtenSamples,
    val muxStage: RecordingStage = RecordingStage.CODEC,
    val gopRejected: Long = 0,
    val lateRejected: Long = 0,
    val backlogRejected: Long = 0,
    val ioUs: Long = 0,
    val syncUs: Long = 0,
    val rotationUs: Long = 0,
    val remainingMs: Long = -1,
    val observedBytesPerSecond: Long = 0,
    val gopWaitUs: Long = 0,
    // The latest capture and completed write use the same session timeline. -1 until the first write.
    val writeLagMs: Long = -1,
)
