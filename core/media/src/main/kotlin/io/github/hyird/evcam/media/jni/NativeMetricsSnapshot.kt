package io.github.hyird.evcam.media.jni

import io.github.hyird.evcam.domain.camera.CAMERA_SLOT_COUNT
import io.github.hyird.evcam.media.recording.RecordingMetrics
import io.github.hyird.evcam.media.recording.RecordingStage

/** Reuse one buffer. A mismatched native layout must never masquerade as valid recording state. */
internal class NativeMetricsSnapshot {
    private val values = LongArray(MetricLayout.HEADER_SIZE + MetricLayout.STRIDE * CAMERA_SLOT_COUNT)

    fun read(handle: Long) {
        check(GlesNative.readMetrics(handle, MetricLayout.VERSION, values)) {
            "Incompatible media metrics: version=${MetricLayout.VERSION} size=${values.size}"
        }
    }

    val compositeFrames: Long get() = values[MetricLayout.COMPOSITE_FRAMES]
    val compositeFpsMilli: Long get() = values[MetricLayout.COMPOSITE_FPS_MILLI]
    val active: Boolean get() = values[MetricLayout.ACTIVE] != 0L
    val terminal: Boolean get() = values[MetricLayout.TERMINAL] != 0L
    val boundOutputs: Long get() = values[MetricLayout.BOUND_OUTPUTS]
    val readyOutputs: Long get() = values[MetricLayout.READY_OUTPUTS]
    val destinationId: Long get() = values[MetricLayout.DESTINATION_ID]
    val attemptId: Long get() = values[MetricLayout.ATTEMPT_ID]
    val fault: RecordingStage get() = RecordingStage.fromCode(values[MetricLayout.FAULT].toInt())
    val onlineMask: Int get() = values[MetricLayout.ONLINE_MASK].toInt()
    fun online(index: Int): Boolean = onlineMask and (1 shl index) != 0
    fun latched(index: Int): Long = values[slot(index) + MetricLayout.LATCHED]
    fun previewFrames(index: Int): Long = values[slot(index) + MetricLayout.PREVIEWS]
    private fun slot(index: Int) = MetricLayout.HEADER_SIZE + index * MetricLayout.STRIDE

    fun recording() = RecordingMetrics(
        requestedFrames = values[MetricLayout.REQUESTED],
        renderedFrames = values[MetricLayout.RENDERED],
        writtenSamples = values[MetricLayout.WRITTEN],
        droppedFrames = values[MetricLayout.DROPPED],
        segmentIndex = values[MetricLayout.SEGMENT].toInt(),
        bytesWritten = values[MetricLayout.BYTES],
        bitrate = values[MetricLayout.BITRATE].toInt(),
        dequeuedSamples = values[MetricLayout.DEQUEUED],
        muxStage = RecordingStage.fromCode(values[MetricLayout.MUX_STAGE].toInt()),
        gopRejected = values[MetricLayout.GOP_REJECTED],
        lateRejected = values[MetricLayout.LATE_REJECTED],
        backlogRejected = values[MetricLayout.BACKLOG_REJECTED],
        ispRejected = values[MetricLayout.ISP_REJECTED],
        ioUs = values[MetricLayout.IO_US],
        syncUs = values[MetricLayout.SYNC_US],
        rotationUs = values[MetricLayout.ROTATION_US],
        remainingMs = values[MetricLayout.REMAINING_MS],
        observedBytesPerSecond = values[MetricLayout.OBSERVED_BYTES_PER_SECOND],
        gopWaitUs = values[MetricLayout.GOP_WAIT_US],
        writeLagMs = values[MetricLayout.WRITE_LAG_MS],
    )
}
