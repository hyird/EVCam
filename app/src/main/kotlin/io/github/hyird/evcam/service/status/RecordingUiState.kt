package io.github.hyird.evcam.service.status

import io.github.hyird.evcam.domain.camera.CameraStatus
import io.github.hyird.evcam.domain.camera.RecordingPhase

/** Intent determines the next button action; only confirmed writes determine the recording indicator. */
data class RecordingUiState(
    val camera: CameraStatus,
    val wanted: Boolean = false,
    val suspended: Boolean = false,
    val locking: Boolean = false,
) {
    val canLock: Boolean get() = camera.recording && wanted && !suspended && !camera.locked && !locking

    /** The text contains live counters; everything else changes the meaning of the controls. */
    internal fun sameTransition(other: RecordingUiState): Boolean =
        wanted == other.wanted && suspended == other.suspended && locking == other.locking &&
            camera.phase == other.camera.phase && camera.locked == other.camera.locked &&
            camera.notice == other.camera.notice

    internal val summary: String get() = when {
        camera.recording && camera.locked -> "$label · 已锁定"
        camera.recording && locking -> "$label · 锁定中"
        else -> label
    }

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
