package io.github.hyird.evcam.domain.camera

enum class RecordingPhase { IDLE, STARTING, RECORDING, RECOVERING, FAILED }

data class CameraStatus(
    val text: String,
    val phase: RecordingPhase = RecordingPhase.IDLE,
    val locked: Boolean = false,
    /** User-visible state changes, independent of the periodically sampled counters. */
    val notice: String = "",
) {
    val recording: Boolean get() = phase == RecordingPhase.RECORDING
}
