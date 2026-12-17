package io.github.hyird.evcam.service.status

import io.github.hyird.evcam.domain.camera.CameraStatus
import io.github.hyird.evcam.domain.camera.RecordingPhase
import io.github.hyird.evcam.media.camera.CameraSnapshot
import io.github.hyird.evcam.media.camera.CameraUnavailable
import io.github.hyird.evcam.media.camera.EncoderFailureCause
import io.github.hyird.evcam.media.camera.EncoderMode
import io.github.hyird.evcam.media.camera.EncoderRecovery
import io.github.hyird.evcam.media.camera.RecordingNotice
import io.github.hyird.evcam.media.camera.RecordingStats
import io.github.hyird.evcam.media.camera.RecordingStorage
import java.util.Locale

fun CameraSnapshot.present(): CameraStatus {
    val reason = when (unavailable) {
        CameraUnavailable.DISPLAY_OFF -> "屏幕已关闭，摄像头已释放"
        CameraUnavailable.NO_PERMISSION -> "请授予相机权限"
        CameraUnavailable.INIT_FAILED -> "画面合成初始化失败，正在重试"
        null -> null
    }
    if (reason != null) {
        val failure = if (completion?.failed == true) RecordingNotice.SaveFailed.message() else ""
        val warning = when {
            unavailable == CameraUnavailable.DISPLAY_OFF -> failure
            failure.isEmpty() -> reason
            else -> "$reason · $failure"
        }
        return CameraStatus(if (failure.isEmpty()) reason else "$reason · $failure", phase, warning)
    }
    val message = buildString {
        fun separate() {
            if (isNotEmpty()) append(" · ")
        }
        notice?.let { append(it.message()) }
        if (completion?.failed == true && notice != RecordingNotice.SaveFailed) {
            separate()
            append(RecordingNotice.SaveFailed.message())
        }
        if (fallingBack) {
            separate()
            append("U 盘不可用，已改用内部存储")
        }
        val unsupported = cameras.firstNotNullOfOrNull { it.unsupportedSize }
        if (unsupported != null) {
            separate()
            var first = true
            for (camera in cameras) {
                if (camera.unsupportedSize == null) continue
                if (!first) append('、')
                append(camera.spec.label)
                first = false
            }
            append("不支持 ${unsupported.width}x${unsupported.height}")
        }
        var offline = false
        for (camera in cameras) {
            if (camera.live || camera.unsupportedSize != null) continue
            if (offline) append('、') else separate()
            append(camera.spec.label)
            offline = true
        }
        if (offline) append("离线，重连中")
    }
    val text = buildString {
        when (phase) {
            RecordingPhase.IDLE -> append("未录制")
            RecordingPhase.PREPARING -> append("准备录制")
            RecordingPhase.STOPPING -> append("停止中")
            RecordingPhase.FINALIZING -> append("正在保存录像")
            RecordingPhase.STARTING -> append("启动中")
            RecordingPhase.RECORDING -> {
                val seconds = requireNotNull(recording).elapsedSeconds
                append(String.format(Locale.US, "录制中 %02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60))
            }
            RecordingPhase.RECOVERING -> append("恢复中")
            RecordingPhase.FAILED -> append("录制失败")
        }
        if (message.isNotEmpty()) append(" · ").append(message)
        recording?.let { appendStats(it) }
        for (camera in cameras) {
            append(if (camera.index % 2 == 0) "\n" else "   ")
            append(camera.spec.label).append('[').append(camera.spec.cameraId).append("] ")
            if (!camera.live) append("离线")
            else append(String.format(Locale.US, "%.1f fps", camera.fps))
        }
    }
    return CameraStatus(text, phase, message)
}

private fun StringBuilder.appendStats(stats: RecordingStats) {
    append(if (stats.hevc) "\nH.265" else "\nH.264")
    append(when (stats.mode) {
        EncoderMode.DUAL_HARDWARE -> " 双硬编 "
        EncoderMode.HARDWARE -> " 单硬编 "
        EncoderMode.SOFTWARE -> " 软编 "
    })
    append("${stats.width}×${stats.height}")
    when (stats.storage) {
        RecordingStorage.USB -> append(" · U 盘")
        RecordingStorage.PUBLIC_DCIM -> append(" · DCIM")
        RecordingStorage.INTERNAL -> append(" · 内部存储")
        null -> Unit
    }
    if (stats.segment > 0) append(" · 第 ${stats.segment} 段")
    append(String.format(Locale.US, "\n实录 %.1f fps · 丢帧 %.1f%% · 实写 %.2f Mbps · 目标 %.2f Mbps",
        stats.fps, stats.droppedPercent, stats.bytesPerSecond * 8 / 1_000_000, stats.bitrate / 1_000_000.0))
}

private fun RecordingNotice.message(): String = when (this) {
    RecordingNotice.WaitingForCamera -> "等待摄像头恢复，暂无有效画面"
    RecordingNotice.WaitingForFrame -> "等待首个有效录像帧"
    RecordingNotice.WriteStalled -> "录像写入停滞，正在检查编码器和存储"
    RecordingNotice.UsbRemoved -> "U 盘已移除，正在切换存储位置"
    RecordingNotice.UsbUnwritable -> "U 盘不可写，正在切换存储位置"
    RecordingNotice.StorageUnavailable -> "存储不可写或空间不足，请检查目录、权限和预留空间，稍后自动重试"
    RecordingNotice.SaveFailed -> "上一段未能正常保存，请检查存储设备"
    is RecordingNotice.UnsupportedEncoder -> "所选编码格式没有支持 ${width}x${height} 和最低目标码率的编码器，稍后自动重试"
    is RecordingNotice.EncoderFailure -> {
        val reason = when (cause) {
            EncoderFailureCause.INTERRUPTED -> "编码中断"
            EncoderFailureCause.STALLED -> "编码器长时间未写入"
            EncoderFailureCause.START_FAILED -> "编码器启动失败"
        }
        when (recovery) {
            EncoderRecovery.SINGLE -> "$reason，正在回退单编码器"
            EncoderRecovery.SWITCH -> "$reason，正在切换同分辨率编码器"
            EncoderRecovery.EXHAUSTED -> "$reason，暂无可用的同分辨率编码器，稍后自动重试"
        }
    }
}
