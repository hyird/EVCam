package io.github.hyird.evcam.media.jni

import io.github.hyird.evcam.domain.camera.CAMERA_SLOT_COUNT
import io.github.hyird.evcam.media.recording.RecordingMetrics
import io.github.hyird.evcam.media.recording.RecordingStage

/** Render counters are copied from the same published tick, never queried field by field. */
internal class NativeMetricsSnapshot {
    private val values = LongArray(HEADER + 2 * CAMERA_SLOT_COUNT)
    fun read(handle: Long) = GlesNative.readMetrics(handle, values)
    val compositeFrames: Long get() = values[0]
    val compositeFpsMilli: Long get() = values[1]
    fun recording() = RecordingMetrics(
        requestedFrames = values[2], renderedFrames = values[3], writtenSamples = values[4],
        droppedFrames = values[5], segmentIndex = values[6].toInt(), bytesWritten = values[7], bitrate = values[8].toInt(),
        dequeuedSamples = values[12], muxStage = RecordingStage.entries[values[13].toInt()],
        gopRejected = values[14], lateRejected = values[15], backlogRejected = values[16],
        ioUs = values[17], syncUs = values[18], rotationUs = values[19],
        remainingMs = values[20], observedBytesPerSecond = values[21], gopWaitUs = values[22],
        writeLagMs = values[23],
    )
    val active: Boolean get() = values[9] != 0L
    val fault: RecordingStage get() = RecordingStage.entries[values[10].toInt()]
    val onlineMask: Int get() = values[11].toInt()
    fun online(index: Int): Boolean = onlineMask and (1 shl index) != 0
    fun latched(index: Int): Long = values[HEADER + 2 * index]
    fun previewFrames(index: Int): Long = values[HEADER + 2 * index + 1]

    private companion object { const val HEADER = 24 }
}
