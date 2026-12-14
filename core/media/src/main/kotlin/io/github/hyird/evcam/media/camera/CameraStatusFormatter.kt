package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.domain.camera.CameraStatus
import io.github.hyird.evcam.domain.camera.RecordingPhase
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation
import java.util.Locale

internal fun cameraStatus(slots: List<CameraSlot>, recorder: CameraRecordingController, now: Long): CameraStatus {
    val notice = buildString {
        fun add(message: String) {
            if (isNotEmpty()) append(" · ")
            append(message)
        }
        if (recorder.notice.isNotEmpty()) add(recorder.notice)
        if (recorder.fallingBack) add("U 盘不可用，已改用内部存储")
        val unsupported = slots.filter { it.unsupportedSize != null }
        if (unsupported.isNotEmpty()) {
            add(unsupported.joinToString("、") { it.spec.label } + "不支持 ${unsupported.first().unsupportedSize}")
        }
        val offline = slots.filter { !it.live && it.unsupportedSize == null }
        if (offline.isNotEmpty()) add(offline.joinToString("、") { it.spec.label } + "离线，重连中")
    }
    val text = buildString {
        val progress = recorder.progress
        when (recorder.phase) {
            RecordingPhase.IDLE -> append("未录制")
            RecordingPhase.STARTING -> append("启动中")
            RecordingPhase.RECORDING -> {
                val seconds = (now - requireNotNull(progress).startedAt).coerceAtLeast(0) / 1_000
                append(String.format(Locale.US, "录制中 %02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60))
            }
            RecordingPhase.RECOVERING -> append("恢复中")
            RecordingPhase.FAILED -> append("录制失败")
        }
        if (notice.isNotEmpty()) append(" · ").append(notice)
        val profile = recorder.profile
        if (profile != null && progress != null) {
            append(if (profile.hevc) "\nH.265" else "\nH.264")
            append(when {
                profile.dual -> " 双硬编 "
                profile.hardware -> " 单硬编 "
                else -> " 软编 "
            })
            append("${profile.width}×${profile.height} · ")
            append(when (recorder.location) {
                StorageLocation.USB -> "U 盘"
                StorageLocation.PUBLIC_DCIM -> "DCIM"
                else -> "内部存储"
            })
            if (recorder.segment > 0) append(" · 第 ${recorder.segment} 段")
            append(String.format(Locale.US, "\n实录 %.1f fps · 丢帧 %.1f%% · 实写 %.2f Mbps · 目标 %.2f Mbps",
                progress.fps, progress.droppedPercent, progress.bytesPerSecond * 8 / 1_000_000, recorder.bitrate / 1_000_000.0))
        }
        for (slot in slots) {
            append(if (slot.index % 2 == 0) "\n" else "   ")
            append(slot.spec.label).append('[').append(slot.spec.cameraId).append("] ")
            if (!slot.live) append("离线")
            else append(String.format(Locale.US, "%.1f fps", slot.fps))
        }
    }
    return CameraStatus(text, recorder.phase, notice)
}
