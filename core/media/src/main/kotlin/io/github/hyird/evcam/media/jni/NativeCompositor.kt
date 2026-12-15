package io.github.hyird.evcam.media.jni

import android.graphics.SurfaceTexture
import android.os.Handler
import android.view.Surface
import io.github.hyird.evcam.domain.camera.CAMERA_SLOT_COUNT
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.domain.settings.FisheyeParams
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.media.playback.PlaybackCacheMaintainer
import io.github.hyird.evcam.media.recording.EncodingProfile
import java.io.File

/** Only the EGL Looper may signal frames outside the serialized control coroutine. */
internal class NativeCompositor : AutoCloseable {
    private var handle = if (GlesNative.isLoaded) GlesNative.create() else 0L
    val isAvailable: Boolean get() = handle != 0L
    val frameHandler by lazy(LazyThreadSafetyMode.NONE) { Handler(GlesNative.frameLooper(handle)) }
    private val metrics = NativeMetricsSnapshot()

    fun configure(lenses: SettingsSnapshot.Fisheye): Boolean {
        if (!isAvailable) return false
        // One contiguous buffer on settings changes only. Order matches readProfiles in render_jni.cpp.
        val profiles = FloatArray(2 * CAMERA_SLOT_COUNT * 11)
        var i = 0
        fun append(p: FisheyeParams) {
            profiles[i++] = p.k1
            profiles[i++] = p.k2
            profiles[i++] = p.k3
            profiles[i++] = p.k4
            profiles[i++] = p.zoom
            profiles[i++] = p.centerX
            profiles[i++] = p.centerY
            profiles[i++] = p.fx
            profiles[i++] = p.fy
            profiles[i++] = p.sourceWidth
            profiles[i++] = p.sourceHeight
        }
        repeat(CAMERA_SLOT_COUNT) { append(lenses.paramsForIndex(it)) }
        repeat(CAMERA_SLOT_COUNT) { append(lenses.blindSpotParamsForIndex(it)) }
        return GlesNative.configure(handle, lenses.enabled, lenses.blindSpotEnabled, profiles)
    }

    fun createTexture(index: Int): Int = GlesNative.createTexture(handle, index)
    fun bindInput(index: Int, texture: SurfaceTexture): Boolean = GlesNative.bindInput(handle, index, texture)
    fun destroyInput(index: Int) = GlesNative.destroyInput(handle, index)
    fun signalFrame(index: Int) = GlesNative.signalFrame(handle, index)

    fun setComposite(surface: Surface?): Boolean = isAvailable && GlesNative.setComposite(handle, surface)

    fun setPreview(index: Int, surface: Surface?, blindSpot: Boolean = false, secondary: Boolean = false, rotation: Int = 0): Boolean =
        isAvailable && GlesNative.setPreview(handle, index, surface, secondary, blindSpot, rotation)

    fun setCorrection(index: Int, value: BlindSpotCorrection): Boolean = with(value) {
        isAvailable && GlesNative.setCorrection(handle, index, scaleX, scaleY, translateX, translateY, rotation, mirrorH, mirrorV)
    }

    fun startRecording(
        directory: File, profile: EncodingProfile, durationMs: Long, wallMs: Long, reserve: Long,
        listener: PlaybackCacheMaintainer.SegmentListener,
    ): Boolean = GlesNative.startRecording(handle, directory.absolutePath, profile.width, profile.height,
        profile.bitrate, profile.rateHint, durationMs, wallMs, reserve, profile.codecName, profile.hevc, listener, profile.dual)

    fun requestBitrate(bitrate: Int) = GlesNative.requestBitrate(handle, bitrate)
    fun configureNext(directory: File, durationMs: Long, reserve: Long) =
        GlesNative.configureNext(handle, directory.absolutePath, durationMs, reserve)

    fun usingDirectory(directory: File): Boolean = GlesNative.usingDirectory(handle, directory.absolutePath)
    suspend fun stopRecording(released: () -> Unit) = GlesNative.stopRecording(handle, 2_000L, released)
    fun recordingError() = GlesNative.recordingError(handle)

    // Borrowed until the next call. No per-frame JNI array allocation.
    fun metrics(): NativeMetricsSnapshot {
        if (isAvailable) metrics.read(handle)
        return metrics
    }

    fun lastError(): String = if (GlesNative.isLoaded) GlesNative.getLastError() else "Media library unavailable"

    override fun close() {
        if (isAvailable) GlesNative.release(handle)
        handle = 0L
    }
}
