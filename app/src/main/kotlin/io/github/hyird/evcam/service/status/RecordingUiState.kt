package io.github.hyird.evcam.service.status

import io.github.hyird.evcam.domain.camera.CameraStatus
import io.github.hyird.evcam.domain.camera.RecordingPhase

/** Intent determines the next button action; only confirmed writes determine the recording indicator. */
data class RecordingUiState(
    val camera: CameraStatus,
    val wanted: Boolean = false,
    val suspended: Boolean = false,
) {
    /** The text contains live counters; everything else changes the meaning of the controls. */
    internal fun sameTransition(other: RecordingUiState): Boolean =
        wanted == other.wanted && suspended == other.suspended &&
            camera.phase == other.camera.phase && camera.notice == other.camera.notice

    val label: String get() = when {
        suspended -> "录制暂停"
        !wanted && camera.recording -> "停止中"
        else -> when (camera.phase) {
            RecordingPhase.IDLE -> if (wanted) "准备录制" else "未录制"
            RecordingPhase.STARTING -> "启动中"
            RecordingPhase.RECORDING -> "录制中"
            RecordingPhase.RECOVERING -> "重试中"
            RecordingPhase.FAILED -> "录制失败"
        }
    }
}
