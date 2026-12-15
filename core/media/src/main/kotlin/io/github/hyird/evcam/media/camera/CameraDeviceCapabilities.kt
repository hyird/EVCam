package io.github.hyird.evcam.media.camera

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.StreamConfigurationMap
import android.util.Size
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.concurrent.MediaParallelism
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.RecordingConfig
import io.github.hyird.evcam.platform.settings.RecordingSettings
import io.github.hyird.evcam.platform.settings.SettingsRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext

object CameraDeviceCapabilities {
    private const val TAG = "CameraCapabilities"

    internal data class Input(val minFps: Int, val maxFps: Int, val rateHint: Int)

    suspend fun resolveRecordingConfig(
        context: Context,
        settings: SettingsSnapshot.Recording = SettingsRepository.recordingSettings(context),
        available: List<Size>? = null,
    ): RecordingConfig {
        val sizes = when {
            settings.hasExplicitResolution -> emptyList()
            available != null -> available
            else -> loadSupportedSizes(context)
        }
        return RecordingSettings.resolveConfig(settings, sizes)
    }

    suspend fun loadSupportedSizes(context: Context): List<Size> = withContext(MediaParallelism.cameraIo) {
        val app = context.applicationContext
        val manager = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val available = runCatching { manager.cameraIdList }.getOrElse {
            AppLog.e(TAG, "read cameraIdList failed", it)
            return@withContext emptyList()
        }
        val mapping = SettingsRepository.vehicleConfig(app).mappingFor(available)
        val ids = with(mapping) { setOf(front, back, left, right).intersect(available.asList()) }
        val support = mutableMapOf<Size, Int>()
        val outputsById = ids.map { id -> async { sizesForCamera(manager, id) } }.awaitAll()
        for (outputs in outputsById) {
            for (size in outputs) {
                if (size.width > 0 && size.height > 0) support[size] = (support[size] ?: 0) + 1
            }
        }
        support.keys.sortedWith(
            compareByDescending<Size> { support.getValue(it) }
                .thenByDescending { it.width.toLong() * it.height }
                .thenByDescending { it.width },
        )
    }

    internal fun input(manager: CameraManager, cameraId: String, size: Size): Input? {
        val camera = manager.getCameraCharacteristics(cameraId)
        val map = camera.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val format = selectFormat(map, size) ?: return null
        val minFrameNs = try {
            map.getOutputMinFrameDuration(format, size)
        } catch (error: IllegalArgumentException) {
            AppLog.w("CameraEngine", "No frame duration for camera=$cameraId size=$size", error)
            0L
        }
        val ranges = camera.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        val ceiling = sensorCeiling(minFrameNs)
        val fps = ranges?.let { fastestRange(it, ceiling, { range -> range.lower }, { range -> range.upper }) }
        val hint = minOf(ceiling, fps?.upper ?: Int.MAX_VALUE)
        AppLog.i("CameraEngine", "camera=$cameraId size=$size format=0x${format.toString(16)} minFrameNs=$minFrameNs preview=${fps ?: "device default"}")
        return Input(fps?.lower ?: 0, fps?.upper ?: 0, if (hint == Int.MAX_VALUE) 0 else hint)
    }

    private fun selectFormat(map: StreamConfigurationMap, size: Size): Int? = when {
        map.getOutputSizes(ImageFormat.PRIVATE)?.contains(size) == true -> ImageFormat.PRIVATE
        map.getOutputSizes(ImageFormat.YUV_420_888)?.contains(size) == true -> ImageFormat.YUV_420_888
        else -> null
    }

    private fun sizesForCamera(manager: CameraManager, id: String): Array<Size> = try {
        val map = manager.getCameraCharacteristics(id)
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val priv = map?.getOutputSizes(ImageFormat.PRIVATE)
        if (!priv.isNullOrEmpty()) priv
        else map?.getOutputSizes(ImageFormat.YUV_420_888) ?: emptyArray()
    } catch (error: CameraAccessException) {
        AppLog.e(TAG, "read supported sizes failed camera=$id", error)
        emptyArray()
    } catch (error: RuntimeException) {
        AppLog.e(TAG, "read supported sizes failed camera=$id", error)
        emptyArray()
    }
}
