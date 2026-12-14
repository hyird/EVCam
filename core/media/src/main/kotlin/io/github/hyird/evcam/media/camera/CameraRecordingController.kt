package io.github.hyird.evcam.media.camera

import android.content.Context
import android.os.SystemClock
import io.github.hyird.evcam.domain.camera.RecordingPhase
import io.github.hyird.evcam.media.jni.NativeCompositor
import io.github.hyird.evcam.media.jni.NativeMetricsSnapshot
import io.github.hyird.evcam.media.playback.PlaybackCacheMaintainer
import io.github.hyird.evcam.media.recording.EncodingProfile
import io.github.hyird.evcam.media.recording.EncodingProfiles
import io.github.hyird.evcam.media.recording.RecordingProgress
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.RecordingConfig
import io.github.hyird.evcam.platform.settings.StorageCleanupSettings
import io.github.hyird.evcam.platform.storage.StoragePathHelper
import io.github.hyird.evcam.platform.storage.StoragePathHelper.RecordingTarget
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** One recording request can outlive several writers. Only the control coroutine changes ownership. */
internal class CameraRecordingController(
    private val context: Context,
    private val native: NativeCompositor,
) {
    private val segments = PlaybackCacheMaintainer.SegmentListener(context)
    private var encoders = ArrayDeque<EncodingProfile>()
    private var session: Session? = null
    private var retryAt = 0L
    private var changePending = false
    private val route = RecordingRoute(StoragePathHelper.preferredLocation(context))
    private var reserve = StorageCleanupSettings.reservedSpaceBytes(context)
    private var nextProbe = 0L

    var phase = RecordingPhase.IDLE
        private set
    var notice = ""
        private set
    var locked = false
        private set
    val progress get() = session?.progress
    val profile get() = session?.profile
    val segment get() = session?.segment ?: 0
    val bitrate get() = session?.bitrate ?: 0
    val location get() = session?.current?.location
    val fallingBack get() = route.preferred == StorageLocation.USB && location == StorageLocation.INTERNAL

    fun lock(): Boolean = phase == RecordingPhase.RECORDING && native.lockRecording()

    fun settingsChanged() {
        changePending = true
        retryAt = 0
    }

    fun storageChanged(ejectedRoot: String?) {
        if (ejectedRoot == null) {
            route.refresh(StoragePathHelper.preferredLocation(context))
            reserve = StorageCleanupSettings.reservedSpaceBytes(context)
        } else {
            val active = session ?: return
            active.confirmDestination()
            if (route.eject(ejectedRoot, active.current, active.destination, SystemClock.elapsedRealtime())) {
                finish()
                retry("U 盘已移除，正在切换存储位置", 0)
            }
        }
        nextProbe = 0
        settingsChanged()
    }

    suspend fun poll(config: RecordingConfig, slots: List<CameraSlot>, metrics: NativeMetricsSnapshot, now: Long) {
        if (slots.none { it.live }) {
            finish()
            phase = RecordingPhase.RECOVERING
            notice = "等待摄像头恢复，暂无有效画面"
            return
        }
        val current = session
        if (current == null) {
            if (now >= retryAt) start(config, slots.maxOf { it.rateHint }, now)
            return
        }
        current.confirmDestination()
        if (!metrics.active) {
            val storageFailed = metrics.storageFailed
            AppLog.e(TAG, "Writer interrupted: ${native.lastError()}")
            finish()
            if (storageFailed || native.metrics().storageFailed) storageFailure(current.current)
            else encoderFailure("编码中断")
            return
        }
        if (now >= nextProbe) {
            if (current.current.location == StorageLocation.USB && !current.current.directory.canWrite()) {
                finish()
                storageFailure(current.current)
                return
            }
            current.destination = destination(now)
        }
        val stats = metrics.recording()
        current.segment = stats.segmentIndex + 1
        current.bitrate = stats.bitrate
        locked = metrics.locked
        if (current.progress.update(now, stats) == RecordingProgress.Action.RESTART) {
            val saved = finish()
            if (!saved && native.metrics().storageFailed) storageFailure(current.current)
            else encoderFailure("编码器长时间未写入")
            return
        }
        phase = current.progress.phase
        notice = when (phase) {
            RecordingPhase.STARTING -> "等待首个有效录像帧"
            RecordingPhase.RECOVERING -> "录像写入停滞，正在检查编码器和存储"
            else -> ""
        }
        current.update(config)
    }

    private fun destination(now: Long): RecordingTarget {
        nextProbe = if (route.preferred == StorageLocation.USB || location == StorageLocation.USB) now + 5_000L else Long.MAX_VALUE
        return StoragePathHelper.recordingTarget(context, route.target(now))
    }

    private suspend fun start(config: RecordingConfig, fps: Int, now: Long) {
        val target = if (encoders.isEmpty()) coroutineScope {
            val profiles = async(Dispatchers.IO) {
                EncodingProfiles(config.size.width, config.size.height, fps).discover()
            }
            val target = destination(now)
            encoders = profiles.await()
            target
        } else destination(now)
        val profile = encoders.firstOrNull()
        if (profile == null) {
            retry("没有同时支持 ${config.size} 和最低目标码率的编码器", RETRY_MS)
            return
        }
        if (!native.startRecording(target.directory, profile, config.segmentDurationMs, System.currentTimeMillis(), reserve, segments)) {
            val storageFailed = native.metrics().storageFailed
            AppLog.e(TAG, "Start failed: ${profile.codecName} ${profile.width}×${profile.height}: ${native.lastError()}")
            if (storageFailed) storageFailure(target) else encoderFailure("编码器启动失败")
            return
        }
        AppLog.i(TAG, "Started ${profile.codecName} ${profile.width}×${profile.height} hint=${profile.rateHint} target=${target.location}")
        changePending = false
        session = Session(profile, target)
        phase = RecordingPhase.STARTING
        notice = "等待首个有效录像帧"
    }

    private fun storageFailure(target: RecordingTarget) {
        if (target.location == StorageLocation.USB) {
            StoragePathHelper.clearCache()
            route.usbFailed(SystemClock.elapsedRealtime())
            retry("U 盘不可写，正在切换存储位置", 0)
        } else {
            retry("存储不可写或空间不足，请检查目录、权限和预留空间", RETRY_MS)
        }
    }

    private fun encoderFailure(reason: String) {
        encoders.removeFirst()
        if (encoders.isNotEmpty()) retry("$reason，正在切换同分辨率编码器", 0)
        else retry("$reason，暂无可用的同分辨率编码器", RETRY_MS)
    }

    private fun retry(reason: String, delay: Long) {
        phase = if (delay == 0L) RecordingPhase.RECOVERING else RecordingPhase.FAILED
        retryAt = SystemClock.elapsedRealtime() + delay
        notice = if (delay == 0L) reason else "$reason，稍后自动重试"
        AppLog.w(TAG, notice)
    }

    fun stop() {
        if (phase == RecordingPhase.IDLE) return
        notice = if (finish()) "" else "上一段未能正常保存，请检查存储设备"
        phase = RecordingPhase.IDLE
        encoders.clear()
        retryAt = 0
    }

    private fun finish(): Boolean {
        if (session == null) return true
        session = null
        locked = false
        return native.stopRecording().also { if (!it) AppLog.e(TAG, "Recording drain failed: ${native.lastError()}") }
    }

    private inner class Session(
        val profile: EncodingProfile,
        var current: RecordingTarget,
    ) {
        val progress = RecordingProgress(SystemClock.elapsedRealtime())
        var segment = 0
        var bitrate = profile.bitrate
        var destination = current
        private var queued = current
        private var requestedBitrate = profile.bitrate

        // A requested change is not the active path until the writer rotates on a sync sample.
        fun confirmDestination() {
            if (queued != current && native.usingDirectory(queued.directory)) current = queued
        }

        fun update(config: RecordingConfig) {
            val next = profile.adjustedBitrate(requestedBitrate, progress.fps)
            if (next != requestedBitrate) {
                native.requestBitrate(next)
                requestedBitrate = next
            }
            if (!changePending && queued == destination) return
            native.configureNext(destination.directory, config.segmentDurationMs, reserve)
            queued = destination
            changePending = false
        }
    }

    private companion object {
        const val TAG = "CameraRecording"
        const val RETRY_MS = 5_000L
    }
}
