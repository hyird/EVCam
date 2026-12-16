package io.github.hyird.evcam.media.jni

import android.view.Surface
import io.github.hyird.evcam.media.playback.PlaybackCacheMaintainer
import io.github.hyird.evcam.media.recording.RecordingStage
import io.github.hyird.evcam.platform.log.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal object GlesNative {
    val isLoaded = try {
        System.loadLibrary("evcam_media")
        val reader = openLogReader()
        if (reader >= 0) AppLog.attachNativeLog(reader)
        else AppLog.w("EVCamMedia", "Failed to open native diagnostic channel")
        true
    } catch (error: UnsatisfiedLinkError) {
        AppLog.e("EVCamMedia", "Cannot load the media library", error)
        false
    }

    private external fun openLogReader(): Int
    external fun create(): Long
    external fun release(handle: Long)
    external fun configure(handle: Long, main: Boolean, blindSpot: Boolean, profiles: FloatArray): Boolean
    external fun openCameraInput(
        handle: Long, slot: Int, cameraId: String, width: Int, height: Int, minFps: Int, maxFps: Int,
    ): Long
    external fun closeCameraInput(handle: Long, slot: Int, camera: Long)
    external fun createInputSurface(handle: Long, slot: Int, width: Int, height: Int): Surface?
    external fun destroyInput(handle: Long, slot: Int)
    external fun inputTimestamp(handle: Long, slot: Int): Long
    external fun setComposite(handle: Long, surface: Surface?): Boolean
    external fun setPreview(
        handle: Long, slot: Int, surface: Surface?, secondary: Boolean, blindSpot: Boolean, rotation: Int,
    ): Boolean
    external fun setCorrection(
        handle: Long, slot: Int, secondary: Boolean,
        scaleX: Float, scaleY: Float, tx: Float, ty: Float, rotation: Float, mirrorH: Boolean, mirrorV: Boolean,
    ): Boolean
    external fun startRecording(
        handle: Long, directory: String, width: Int, height: Int, bitrate: Int, rateHint: Int,
        segmentDurationMs: Long, wallMs: Long, reserveBytes: Long, codecName: String, hevc: Boolean,
        listener: PlaybackCacheMaintainer.SegmentListener,
        dual: Boolean = false,
        cbr: Boolean = false,
    ): Boolean
    external fun probePublication(directory: String): Boolean
    external fun prepareStorage(
        directory: String, bitrate: Int, durationMs: Long, reserved: Long, measuredBytesPerSecond: Long,
        remainingMs: Long, latest: String?,
    ): Boolean

    private external fun detachRecording(handle: Long): Long
    private external fun joinEncoder(retired: Long)
    private external fun releaseEncoder(handle: Long, retired: Long)
    private external fun finishRecording(retired: Long, timeoutMs: Long): Int
    external fun recordingError(handle: Long): String

    // Detach and GL cleanup use the serial owner. Only the detached generation
    // crosses to IO. EOS has a deadline; file publication is never abandoned.
    suspend fun stopRecording(handle: Long, timeoutMs: Long, released: () -> Unit): RecordingStage =
        withContext(NonCancellable) {
            val retired = detachRecording(handle)
            if (retired == 0L) {
                released()
                return@withContext RecordingStage.NONE
            }
            var result = RecordingStage.CODEC.ordinal
            try {
                try {
                    withContext(Dispatchers.IO) { joinEncoder(retired) }
                    releaseEncoder(handle, retired)
                } finally {
                    released()
                }
            } finally {
                result = withContext(Dispatchers.IO) { finishRecording(retired, timeoutMs) }
            }
            RecordingStage.entries[result]
        }

    external fun requestBitrate(handle: Long, bitrate: Int)
    external fun configureNext(handle: Long, directory: String, segmentDurationMs: Long, reserveBytes: Long)
    external fun usingDirectory(handle: Long, directory: String): Boolean
    external fun readMetrics(handle: Long, version: Int, destination: LongArray): Boolean
    external fun getLastError(): String
}
