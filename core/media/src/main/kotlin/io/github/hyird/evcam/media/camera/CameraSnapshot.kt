package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.domain.camera.CameraSpec
import io.github.hyird.evcam.domain.camera.RecordingPhase
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation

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
    val storage: RecordingStorage,
    val segment: Int,
    val fps: Double,
    val droppedPercent: Double,
    val bytesPerSecond: Double,
    val bitrate: Int,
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
) {
    companion object {
        fun offline(reason: CameraUnavailable, requested: Boolean) = CameraSnapshot(
            phase = if (requested && reason != CameraUnavailable.DISPLAY_OFF) RecordingPhase.FAILED else RecordingPhase.IDLE,
            unavailable = reason,
        )
    }
}

internal fun cameraStatus(
    slots: List<CameraSlot>,
    recorder: CameraRecordingController,
    now: Long,
    compositeSizeLabel: String,
    compositeFrames: Long,
    compositeFpsMilli: Long,
): CameraSnapshot {
    val profile = recorder.profile
    val progress = recorder.progress
    val recording = if (profile == null || progress == null) null else RecordingStats(
        elapsedSeconds = (now - progress.startedAt).coerceAtLeast(0) / 1_000,
        hevc = profile.hevc,
        mode = when {
            profile.dual -> EncoderMode.DUAL_HARDWARE
            profile.hardware -> EncoderMode.HARDWARE
            else -> EncoderMode.SOFTWARE
        },
        width = profile.width,
        height = profile.height,
        storage = when (recorder.location) {
            StorageLocation.USB -> RecordingStorage.USB
            StorageLocation.PUBLIC_DCIM -> RecordingStorage.PUBLIC_DCIM
            StorageLocation.INTERNAL, null -> RecordingStorage.INTERNAL
        },
        segment = recorder.segment,
        fps = progress.fps,
        droppedPercent = progress.droppedPercent,
        bytesPerSecond = progress.bytesPerSecond,
        bitrate = recorder.bitrate,
    )
    return CameraSnapshot(
        phase = recorder.phase,
        notice = recorder.notice,
        fallingBack = recorder.fallingBack,
        recording = recording,
        cameras = buildList(slots.size) {
            for (slot in slots) {
                val size = slot.unsupportedSize?.let { CameraResolution(it.width, it.height) }
                add(CameraHealth(slot.index, slot.spec, slot.live, slot.fps, size))
            }
        },
        compositeSizeLabel = compositeSizeLabel,
        compositeFrames = compositeFrames,
        compositeFpsMilli = compositeFpsMilli,
    )
}
