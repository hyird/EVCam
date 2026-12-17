package io.github.hyird.evcam.service.status

import io.github.hyird.evcam.domain.camera.CameraSpec
import io.github.hyird.evcam.domain.camera.CameraStatus
import io.github.hyird.evcam.domain.camera.RecordingPhase
import io.github.hyird.evcam.media.camera.CameraHealth
import io.github.hyird.evcam.media.camera.CameraResolution
import io.github.hyird.evcam.media.camera.CameraSnapshot
import io.github.hyird.evcam.media.camera.CameraUnavailable
import io.github.hyird.evcam.media.camera.EncoderFailureCause
import io.github.hyird.evcam.media.camera.EncoderMode
import io.github.hyird.evcam.media.camera.EncoderRecovery
import io.github.hyird.evcam.media.camera.RecordingCompletion
import io.github.hyird.evcam.media.camera.RecordingNotice
import io.github.hyird.evcam.media.camera.RecordingStats
import io.github.hyird.evcam.media.camera.RecordingStorage
import org.junit.Assert.assertEquals
import org.junit.Test

class CameraStatusPresenterTest {
    @Test fun displayOffIsAlwaysIdleAndSilentWhileFailuresReflectRecordingIntent() {
        for (requested in listOf(false, true)) {
            val off = CameraSnapshot.offline(CameraUnavailable.DISPLAY_OFF, requested)
            assertEquals(RecordingPhase.IDLE, off.phase)
            assertEquals(CameraStatus("屏幕已关闭，摄像头已释放"), off.present())
            val phase = if (requested) RecordingPhase.FAILED else RecordingPhase.IDLE
            for ((reason, message) in listOf(
                CameraUnavailable.NO_PERMISSION to "请授予相机权限",
                CameraUnavailable.INIT_FAILED to "画面合成初始化失败，正在重试",
            )) {
                val snapshot = CameraSnapshot.offline(reason, requested)
                assertEquals(phase, snapshot.phase)
                assertEquals(CameraStatus(message, phase, message), snapshot.present())
            }
        }
    }

    @Test fun lateFailureRemainsVisibleAfterScreenOffAndDuringRestart() {
        val failure = RecordingCompletion(1, failed = true)
        val screenOff = CameraSnapshot.offline(CameraUnavailable.DISPLAY_OFF, false).copy(completion = failure)
        val warning = "上一段未能正常保存，请检查存储设备"
        assertEquals(warning, screenOff.present().notice)
        val restart = CameraSnapshot(RecordingPhase.PREPARING, completion = failure)
        assertEquals(CameraStatus("准备录制 · $warning", RecordingPhase.PREPARING, warning), restart.present())
        assertEquals("", restart.copy(completion = RecordingCompletion(2, false)).present().notice)
    }

    @Test fun unsupportedInputsAreNotAlsoReportedAsReconnecting() {
        val size = CameraResolution(1920, 1080)
        val cameras = listOf(
            CameraHealth(0, CameraSpec("front", "前", "4"), true, 29.97),
            CameraHealth(1, CameraSpec("back", "后", "5"), false, 9.0),
            CameraHealth(2, CameraSpec("left", "左", "6"), false, 0.0, size),
            CameraHealth(3, CameraSpec("right", "右", "7"), false, 0.0, size),
        )
        val snapshot = CameraSnapshot(RecordingPhase.RECOVERING, notice = RecordingNotice.WriteStalled,
            fallingBack = true, cameras = cameras)
        val notice = "录像写入停滞，正在检查编码器和存储 · U 盘不可用，已改用内部存储 · 左、右不支持 1920x1080 · 后离线，重连中"
        assertEquals(CameraStatus("恢复中 · $notice\n前[4] 30.0 fps   后[5] 离线\n左[6] 离线   右[7] 离线",
            RecordingPhase.RECOVERING, notice), snapshot.present())
    }

    @Test fun writerStatsUseDecimalMbpsAndSegmentIsHiddenBeforeFirstSample() {
        val stats = RecordingStats(3723, true, EncoderMode.DUAL_HARDWARE, 3840, 2160,
            RecordingStorage.USB, 2, 29.94, 0.16, 1_250_000.0, 12_340_000)
        val metrics = "\n实录 29.9 fps · 丢帧 0.2% · 实写 10.00 Mbps · 目标 12.34 Mbps"
        val active = CameraSnapshot(RecordingPhase.RECORDING, recording = stats)
        assertEquals(CameraStatus("录制中 01:02:03\nH.265 双硬编 3840×2160 · U 盘 · 第 2 段$metrics",
            RecordingPhase.RECORDING), active.present())
        val starting = CameraSnapshot(RecordingPhase.STARTING, notice = RecordingNotice.WaitingForFrame,
            recording = stats.copy(hevc = false, mode = EncoderMode.HARDWARE, storage = RecordingStorage.PUBLIC_DCIM, segment = 0))
        assertEquals(CameraStatus("启动中 · 等待首个有效录像帧\nH.264 单硬编 3840×2160 · DCIM$metrics",
            RecordingPhase.STARTING, "等待首个有效录像帧"), starting.present())
    }

    @Test fun delayedFailuresAloneIncludeRetrySuffix() {
        fun check(phase: RecordingPhase, prefix: String, notice: RecordingNotice, expected: String) {
            assertEquals(CameraStatus("$prefix · $expected", phase, expected), CameraSnapshot(phase, notice = notice).present())
        }
        check(RecordingPhase.IDLE, "未录制", RecordingNotice.SaveFailed, "上一段未能正常保存，请检查存储设备")
        check(RecordingPhase.RECOVERING, "恢复中", RecordingNotice.WaitingForCamera, "等待摄像头恢复，暂无有效画面")
        check(RecordingPhase.RECOVERING, "恢复中", RecordingNotice.UsbRemoved, "U 盘已移除，正在切换存储位置")
        check(RecordingPhase.RECOVERING, "恢复中", RecordingNotice.UsbUnwritable, "U 盘不可写，正在切换存储位置")
        check(RecordingPhase.FAILED, "录制失败", RecordingNotice.StorageUnavailable, "存储不可写或空间不足，请检查目录、权限和预留空间，稍后自动重试")
        check(RecordingPhase.FAILED, "录制失败", RecordingNotice.UnsupportedEncoder(1280, 720),
            "所选编码格式没有支持 1280x720 和最低目标码率的编码器，稍后自动重试")
        check(RecordingPhase.RECOVERING, "恢复中", RecordingNotice.EncoderFailure(EncoderFailureCause.INTERRUPTED, EncoderRecovery.SINGLE),
            "编码中断，正在回退单编码器")
        check(RecordingPhase.RECOVERING, "恢复中", RecordingNotice.EncoderFailure(EncoderFailureCause.STALLED, EncoderRecovery.SWITCH),
            "编码器长时间未写入，正在切换同分辨率编码器")
        check(RecordingPhase.FAILED, "录制失败", RecordingNotice.EncoderFailure(EncoderFailureCause.START_FAILED, EncoderRecovery.EXHAUSTED),
            "编码器启动失败，暂无可用的同分辨率编码器，稍后自动重试")
    }
}
