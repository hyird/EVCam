package io.github.hyird.evcam.service.status

import io.github.hyird.evcam.domain.camera.CameraStatus
import io.github.hyird.evcam.domain.camera.RecordingPhase

/** Intent determines the next button action; only confirmed writes determine the recording indicator. */
data class RecordingUiState(
    val camera: CameraStatus,
    val wanted: Boolean = false,
    val suspended: Boolean = false,
    val previewSizeLabel: String = "--×--",
    val previewFrames: Long = 0L,
    val previewFpsMilli: Long = 0L,
    val previewPaused: Boolean = false,
    val previewLease: Long = 0,
    val saveFailed: Boolean = false,
) {
    val previewReady: Boolean get() = previewLease != 0L

    /** Live frame/rate counters throttle; control, phase, readiness and avoidance transitions deliver immediately. */
    fun sameTransition(other: RecordingUiState): Boolean =
        sameNotificationTransition(other) &&
            previewLease == other.previewLease &&
            previewPaused == other.previewPaused

    /** Foreground notifications do not render preview readiness or pause state. */
    fun sameNotificationTransition(other: RecordingUiState): Boolean =
        wanted == other.wanted &&
            suspended == other.suspended &&
            camera.phase == other.camera.phase &&
            saveFailed == other.saveFailed &&
            camera.notice == other.camera.notice

    val label: String get() = when {
        suspended -> "录制暂停"
        !wanted && camera.recording -> "停止中"
        else -> when (camera.phase) {
            RecordingPhase.IDLE -> if (wanted) "准备录制" else "未录制"
            RecordingPhase.PREPARING -> "准备录制"
            RecordingPhase.STOPPING -> "停止中"
            RecordingPhase.FINALIZING -> "正在保存录像"
            RecordingPhase.STARTING -> "启动中"
            RecordingPhase.RECORDING -> "录制中"
            RecordingPhase.RECOVERING -> "重试中"
            RecordingPhase.FAILED -> "录制失败"
        }
    }
}
