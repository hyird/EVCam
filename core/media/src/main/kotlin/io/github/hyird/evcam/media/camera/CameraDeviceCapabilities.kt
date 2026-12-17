package io.github.hyird.evcam.media.camera

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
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

    suspend fun loadSupportedSizes(
        context: Context,
        vehicle: SettingsSnapshot.Vehicle = SettingsRepository.vehicleConfig(context),
    ): List<Size> = withContext(MediaParallelism.cameraIo) {
        val app = context.applicationContext
        val manager = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val available = runCatching { manager.cameraIdList }.getOrElse {
            AppLog.e(TAG, "read cameraIdList failed", it)
            return@withContext emptyList()
        }
        val mapping = vehicle.mappingFor(available)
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

    internal fun inputs(
        manager: CameraManager, cameraId: String, size: Size, timedOut: CaptureFormat?,
    ): List<CapturePlan> {
        val camera = manager.getCameraCharacteristics(cameraId)
        val map = camera.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
        val ranges = camera.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        return capturePlans(cameraId, size.width, size.height, ranges, { it.lower }, { it.upper }, timedOut) { format ->
            if (map.getOutputSizes(format.code)?.contains(size) != true) return@capturePlans null
            try {
                map.getOutputMinFrameDuration(format.code, size)
            } catch (error: IllegalArgumentException) {
                AppLog.w(TAG, "No frame duration for camera=$cameraId size=$size format=$format", error)
                0L
            }
        }
    }

    private fun sizesForCamera(manager: CameraManager, id: String): Set<Size> = try {
        val map = manager.getCameraCharacteristics(id)
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        // A size advertised in both formats counts once for this camera.
        buildSet {
            if (map != null) for (format in CaptureFormat.entries) {
                map.getOutputSizes(format.code)?.let { addAll(it) }
            }
        }
    } catch (error: CameraAccessException) {
        AppLog.e(TAG, "read supported sizes failed camera=$id", error)
        emptySet()
    } catch (error: RuntimeException) {
        AppLog.e(TAG, "read supported sizes failed camera=$id", error)
        emptySet()
    }
}
