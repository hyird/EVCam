package io.github.hyird.evcam.media.jni

import android.view.Surface
import io.github.hyird.evcam.domain.camera.CAMERA_SLOT_COUNT
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.domain.settings.FisheyeParams
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.media.playback.PlaybackCacheMaintainer
import io.github.hyird.evcam.media.recording.EncodingProfile
import java.io.File

/** Serialized by the CameraEngine control coroutine and its slot hardware transitions. */
internal class NativeCompositor : AutoCloseable {
    private var handle = if (GlesNative.isLoaded) GlesNative.create() else 0L
    val isAvailable: Boolean get() = handle != 0L
    private val metrics = NativeMetricsSnapshot()

    fun configure(lenses: SettingsSnapshot.Fisheye): Boolean {
        if (!isAvailable) return false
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

    fun openCameraInput(
        index: Int, cameraId: String, width: Int, height: Int, minFps: Int, maxFps: Int,
    ): Long = if (isAvailable) {
        GlesNative.openCameraInput(handle, index, cameraId, width, height, minFps, maxFps)
    } else 0L

    fun closeCameraInput(index: Int, camera: Long) {
        if (isAvailable && camera != 0L) GlesNative.closeCameraInput(handle, index, camera)
    }

    fun setComposite(surface: Surface?): Boolean = isAvailable && GlesNative.setComposite(handle, surface)

    fun setPreview(
        index: Int, surface: Surface?, blindSpot: Boolean = false, secondary: Boolean = false, rotation: Int = 0,
    ): Boolean = isAvailable && GlesNative.setPreview(handle, index, surface, secondary, blindSpot, rotation)

    fun setCorrection(index: Int, secondary: Boolean, value: BlindSpotCorrection): Boolean = with(value) {
        isAvailable && GlesNative.setCorrection(
            handle, index, secondary, scaleX, scaleY, translateX, translateY, rotation, mirrorH, mirrorV,
        )
    }

    fun startRecording(
        directory: File, profile: EncodingProfile, durationMs: Long, wallMs: Long, reserve: Long,
        listener: PlaybackCacheMaintainer.SegmentListener,
    ): Boolean = GlesNative.startRecording(
        handle, directory.absolutePath, profile.width, profile.height,
        profile.bitrate, profile.rateHint, durationMs, wallMs, reserve, profile.codecName, profile.hevc,
        listener, profile.dual, profile.cbr,
    )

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
