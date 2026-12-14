package io.github.hyird.evcam.media.jni

import android.graphics.SurfaceTexture
import android.os.Looper
import android.view.Surface
import io.github.hyird.evcam.media.playback.PlaybackCacheMaintainer
import io.github.hyird.evcam.platform.log.AppLog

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
    ): Boolean
    external fun stopRecording(handle: Long, timeoutMs: Long): Boolean
    external fun requestBitrate(handle: Long, bitrate: Int)
    external fun configureNext(handle: Long, directory: String, segmentDurationMs: Long, reserveBytes: Long)
    external fun usingDirectory(handle: Long, directory: String): Boolean
    external fun lockRecording(handle: Long): Boolean
    external fun readMetrics(handle: Long, destination: LongArray)
    external fun getLastError(): String
}
