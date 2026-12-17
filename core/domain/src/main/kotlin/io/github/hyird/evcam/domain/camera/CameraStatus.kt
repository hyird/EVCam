package io.github.hyird.evcam.domain.camera

enum class RecordingPhase { IDLE, PREPARING, STARTING, RECORDING, STOPPING, FINALIZING, RECOVERING, FAILED }

data class CameraStatus(
    val text: String,
    val phase: RecordingPhase = RecordingPhase.IDLE,
    /** User-visible state changes, independent of the periodically sampled counters. */
    val notice: String = "",
) {
    val recording: Boolean get() = phase == RecordingPhase.RECORDING
}
