package io.github.hyird.evcam.media.jni

import io.github.hyird.evcam.domain.camera.CAMERA_SLOT_COUNT
import io.github.hyird.evcam.media.recording.RecordingMetrics

/** Render counters are copied from the same published tick, never queried field by field. */
internal class NativeMetricsSnapshot {
    private val values = LongArray(HEADER + 2 * CAMERA_SLOT_COUNT)
    fun read(handle: Long) = GlesNative.readMetrics(handle, values)
    val compositeFrames: Long get() = values[0]
    val compositeFpsMilli: Long get() = values[1]
    fun recording() = RecordingMetrics(values[2], values[3], values[4], values[5], values[6].toInt(), values[7], values[8].toInt())
    val active: Boolean get() = values[9] != 0L
    val storageFailed: Boolean get() = values[10] != 0L
    val locked: Boolean get() = values[11] != 0L
    val onlineMask: Int get() = values[12].toInt()
    fun online(index: Int): Boolean = onlineMask and (1 shl index) != 0
    fun latched(index: Int): Long = values[HEADER + 2 * index]
    fun previewFrames(index: Int): Long = values[HEADER + 2 * index + 1]

    private companion object { const val HEADER = 13 }
}
