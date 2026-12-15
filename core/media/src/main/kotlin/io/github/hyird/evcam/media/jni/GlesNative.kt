package io.github.hyird.evcam.media.jni

import android.graphics.SurfaceTexture
import android.os.Looper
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
        true
    } catch (error: UnsatisfiedLinkError) {
        AppLog.e("EVCamMedia", "Cannot load the media library", error)
        false
    }

    external fun create(): Long
    external fun frameLooper(handle: Long): Looper
    external fun release(handle: Long)
    external fun configure(handle: Long, main: Boolean, blindSpot: Boolean, profiles: FloatArray): Boolean
    external fun createTexture(handle: Long, slot: Int): Int
    external fun bindInput(handle: Long, slot: Int, texture: SurfaceTexture): Boolean
    external fun destroyInput(handle: Long, slot: Int)
    external fun signalFrame(handle: Long, slot: Int)
    external fun openCamera(cameraId: String, surface: Surface, minFps: Int, maxFps: Int): Long
    external fun closeCamera(camera: Long)
    external fun setComposite(handle: Long, surface: Surface?): Boolean
    external fun setPreview(handle: Long, slot: Int, surface: Surface?, secondary: Boolean, blindSpot: Boolean, rotation: Int): Boolean
    external fun setCorrection(handle: Long, slot: Int, scaleX: Float, scaleY: Float, tx: Float, ty: Float, rotation: Float, mirrorH: Boolean, mirrorV: Boolean): Boolean
    external fun startRecording(
        handle: Long, directory: String, width: Int, height: Int, bitrate: Int, rateHint: Int,
        segmentDurationMs: Long, wallMs: Long, reserveBytes: Long, codecName: String, hevc: Boolean,
        listener: PlaybackCacheMaintainer.SegmentListener,
        dual: Boolean = false,
    ): Boolean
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
            withContext(Dispatchers.IO) { joinEncoder(retired) }
            releaseEncoder(handle, retired)
            val result: Int
            try {
                released()
            } finally {
                result = withContext(Dispatchers.IO) { finishRecording(retired, timeoutMs) }
            }
            RecordingStage.entries[result]
        }

    external fun requestBitrate(handle: Long, bitrate: Int)
    external fun configureNext(handle: Long, directory: String, segmentDurationMs: Long, reserveBytes: Long)
    external fun usingDirectory(handle: Long, directory: String): Boolean
    external fun readMetrics(handle: Long, destination: LongArray)
    external fun getLastError(): String
}
