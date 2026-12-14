package io.github.hyird.evcam.media.recording

internal data class RecordingMetrics(
    val requestedFrames: Long,
    val renderedFrames: Long,
    val encodedSamples: Long,
    val droppedFrames: Long,
    val segmentIndex: Int,
    val bytesWritten: Long,
    val bitrate: Int,
)
