package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation

internal fun cameraStatus(
    slots: List<CameraSlot>,
    recorder: CameraRecordingController,
    now: Long,
    compositeSizeLabel: String,
    compositeFrames: Long,
    compositeFpsMilli: Long,
    previewLease: Long,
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
            StorageLocation.INTERNAL -> RecordingStorage.INTERNAL
            null -> null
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
        previewLease = previewLease,
    )
}
