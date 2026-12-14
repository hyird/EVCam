package io.github.hyird.evcam.platform.settings

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Size
import io.github.hyird.evcam.platform.concurrent.MediaParallelism
import io.github.hyird.evcam.platform.log.AppLog
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext

internal object CameraCapabilityResolver {
    private const val TAG = "CameraCapabilityResolver"

    suspend fun loadSurfaceTextureSizes(context: Context): List<Size> = withContext(MediaParallelism.cameraIo) {
        val manager = context.applicationContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val available = runCatching { manager.cameraIdList }.getOrElse {
            AppLog.e(TAG, "read cameraIdList failed", it)
            return@withContext emptyList()
        }
        val mapping = VehicleModelSettings.getModel(context).mappingFor(available)
        val ids = with(mapping) { setOf(front, back, left, right).intersect(available.asList()) }
        // Prefer the largest shared default. Keep the exact orientation advertised by the HAL.
        val support = mutableMapOf<Size, Int>()
        val outputsById = ids.map { id -> async { sizesForCamera(manager, id) } }.awaitAll()
        for (outputs in outputsById) {
            for (size in outputs) {
                if (size.width > 0 && size.height > 0) support[size] = (support[size] ?: 0) + 1
            }
        }
        support.keys.sortedWith(compareByDescending<Size> { support.getValue(it) }
            .thenByDescending { it.width.toLong() * it.height }.thenByDescending { it.width })
    }

    private fun sizesForCamera(manager: CameraManager, id: String): Array<Size> = try {
        manager.getCameraCharacteristics(id)
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
    } catch (error: CameraAccessException) {
        AppLog.e(TAG, "read supported sizes failed camera=$id", error)
        emptyArray()
    } catch (error: RuntimeException) {
        AppLog.e(TAG, "read supported sizes failed camera=$id", error)
        emptyArray()
    }
}
