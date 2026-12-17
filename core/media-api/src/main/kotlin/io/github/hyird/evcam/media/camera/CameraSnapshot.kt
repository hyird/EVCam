package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.domain.camera.CameraSpec
import io.github.hyird.evcam.domain.camera.RecordingPhase

enum class CameraUnavailable { DISPLAY_OFF, NO_PERMISSION, INIT_FAILED }
enum class EncoderFailureCause { INTERRUPTED, STALLED, START_FAILED }
enum class EncoderRecovery { SINGLE, SWITCH, EXHAUSTED }

sealed interface RecordingNotice {
    data object WaitingForCamera : RecordingNotice
    data object WaitingForFrame : RecordingNotice
    data object WriteStalled : RecordingNotice
    data object UsbRemoved : RecordingNotice
    data object UsbUnwritable : RecordingNotice
    data object StorageUnavailable : RecordingNotice
    data object SaveFailed : RecordingNotice
    data class UnsupportedEncoder(val width: Int, val height: Int) : RecordingNotice
    data class EncoderFailure(val cause: EncoderFailureCause, val recovery: EncoderRecovery) : RecordingNotice
}

data class CameraResolution(val width: Int, val height: Int)

data class CameraHealth(
    val index: Int,
    val spec: CameraSpec,
    val live: Boolean,
    val fps: Double,
    val unsupportedSize: CameraResolution? = null,
)

enum class RecordingStorage { INTERNAL, USB, PUBLIC_DCIM }
enum class EncoderMode { DUAL_HARDWARE, HARDWARE, SOFTWARE }

data class RecordingStats(
    val elapsedSeconds: Long,
    val hevc: Boolean,
    val mode: EncoderMode,
    val width: Int,
    val height: Int,
    val storage: RecordingStorage?,
    val segment: Int,
    val fps: Double,
    val droppedPercent: Double,
    val bytesPerSecond: Double,
    val bitrate: Int,
)

data class RecordingCompletion(val sequence: Long, val failed: Boolean)

data class RecordingDestinationState(
    val preferred: RecordingStorage,
    val pending: String?,
    val active: String?,
    val fallingBack: Boolean,
)

data class CameraSnapshot(
    val phase: RecordingPhase,
    val unavailable: CameraUnavailable? = null,
    val notice: RecordingNotice? = null,
    val fallingBack: Boolean = false,
    val recording: RecordingStats? = null,
    val cameras: List<CameraHealth> = emptyList(),
    val compositeSizeLabel: String = "--×--",
    val compositeFrames: Long = 0L,
    val compositeFpsMilli: Long = 0L,
    val previewLease: Long = 0,
    val completion: RecordingCompletion? = null,
) {
    companion object {
        fun offline(reason: CameraUnavailable, requested: Boolean) = CameraSnapshot(
            phase = if (requested && reason != CameraUnavailable.DISPLAY_OFF) RecordingPhase.FAILED else RecordingPhase.IDLE,
            unavailable = reason,
        )
    }
}
