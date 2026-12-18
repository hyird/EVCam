package io.github.hyird.evcam.media.jni

import android.view.Surface
import io.github.hyird.evcam.domain.camera.CAMERA_SLOT_COUNT
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.media.camera.CapturePlan
import io.github.hyird.evcam.media.playback.SegmentListener
import io.github.hyird.evcam.media.recording.EncodingProfile
import io.github.hyird.evcam.media.recording.RecordingStage
import java.io.File

/** Serialized by the CameraEngine control coroutine and its slot hardware transitions. */
internal class NativeCompositor : AutoCloseable {
    private var handle = if (GlesNative.isLoaded) GlesNative.create() else 0L
    val isAvailable: Boolean get() = handle != 0L
    private val metrics = NativeMetricsSnapshot()
    private var events: ControlSubscription? = null

    fun subscribe(wake: () -> Unit) {
        check(isAvailable && events == null)
        events = ControlSubscription.open(handle, wake)
    }

    fun configure(lenses: SettingsSnapshot.Fisheye): Boolean {
        if (!isAvailable) return false
        val profiles = FloatArray(2 * CAMERA_SLOT_COUNT * LensLayout.STRIDE)
        repeat(CAMERA_SLOT_COUNT) {
            LensLayout.put(profiles, it, lenses.paramsForIndex(it))
            LensLayout.put(profiles, CAMERA_SLOT_COUNT + it, lenses.blindSpotParamsForIndex(it))
        }
        return GlesNative.configure(handle, LensLayout.VERSION, lenses.enabled, lenses.blindSpotEnabled, profiles)
    }

    fun openCameraInput(index: Int, plan: CapturePlan): Long = with(plan) {
        if (isAvailable) GlesNative.openCameraInput(handle, index, cameraId, width, height, format.code, minFps, maxFps)
        else 0L
    }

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
        listener: SegmentListener,
    ): RecordingStage = if (isAvailable) {
        GlesNative.startRecording(handle, directory.absolutePath, profile, durationMs, wallMs, reserve, listener)
    } else RecordingStage.PRESENT

    fun requestBitrate(bitrate: Int) = GlesNative.requestBitrate(handle, bitrate)
    fun configureNext(directory: File, durationMs: Long, reserve: Long, destinationId: Long) =
        GlesNative.configureNext(handle, directory.absolutePath, durationMs, reserve, destinationId)

    suspend fun stopRecording(released: () -> Unit) = GlesNative.stopRecording(handle, 2_000L, released)
    fun recordingError() = GlesNative.recordingError(handle)

    // Borrowed until the next call. No per-frame JNI array allocation.
    fun metrics(): NativeMetricsSnapshot {
        if (isAvailable) metrics.read(handle)
        return metrics
    }

    fun lastError(): String = if (GlesNative.isLoaded) GlesNative.getLastError() else "Media library unavailable"

    override fun close() {
        events?.close()
        events = null
        if (isAvailable) GlesNative.release(handle)
        handle = 0L
    }
}
