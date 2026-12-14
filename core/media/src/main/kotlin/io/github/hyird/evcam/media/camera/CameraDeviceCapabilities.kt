package io.github.hyird.evcam.media.camera

import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Size
import io.github.hyird.evcam.platform.log.AppLog

internal object CameraDeviceCapabilities {
    data class Input(val minFps: Int, val maxFps: Int, val rateHint: Int)

    fun input(manager: CameraManager, cameraId: String, size: Size): Input? {
        val camera = manager.getCameraCharacteristics(cameraId)
        val map = camera.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        if (map.getOutputSizes(SurfaceTexture::class.java)?.contains(size) != true) return null
        val minFrameNs = try {
            map.getOutputMinFrameDuration(SurfaceTexture::class.java, size)
        } catch (error: IllegalArgumentException) {
            AppLog.w("CameraEngine", "No frame duration for camera=$cameraId size=$size", error)
            0L
        }
        val ranges = camera.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        val ceiling = sensorCeiling(minFrameNs)
        val fps = ranges?.let { fastestRange(it, ceiling, { range -> range.lower }, { range -> range.upper }) }
        val hint = minOf(ceiling, fps?.upper ?: Int.MAX_VALUE)
        AppLog.i("CameraEngine", "camera=$cameraId size=$size minFrameNs=$minFrameNs preview=${fps ?: "device default"}")
        return Input(fps?.lower ?: 0, fps?.upper ?: 0, if (hint == Int.MAX_VALUE) 0 else hint)
    }
}
