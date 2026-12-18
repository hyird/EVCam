package io.github.hyird.evcam.media.camera

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Size
import io.github.hyird.evcam.domain.camera.CameraSpec
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.concurrent.MediaParallelism
import io.github.hyird.evcam.platform.log.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val TAG = "CameraCapabilities"

internal class CameraLayout(
    val specs: List<CameraSpec>,
    val sources: Map<String, CameraSource>,
    val supportedSizes: List<Size>?,
)

object CameraDeviceCapabilities {
    /** The settings screen can query without starting or borrowing a service pipeline. */
    suspend fun loadSupportedSizes(context: Context, vehicle: SettingsSnapshot.Vehicle): List<Size> {
        val manager = requireNotNull(context.applicationContext.getSystemService(CameraManager::class.java))
        return layout(manager, vehicle, automatic = true).supportedSizes.orEmpty()
    }

    internal suspend fun layout(
        manager: CameraManager,
        vehicle: SettingsSnapshot.Vehicle,
        automatic: Boolean,
        previous: CameraLayout? = null,
    ): CameraLayout = withContext(MediaParallelism.cameraIo) {
        // The layout and the automatic-size vote must see exactly the same list of devices.
        val ids = if (automatic || vehicle.detectFourCameraLayout) cameraIds(manager) else emptyArray()
        val specs = cameraSpecs(vehicle.mappingFor(ids))
        val sources = buildMap {
            for (spec in specs) getOrPut(spec.cameraId) {
                previous?.sources?.get(spec.cameraId) ?: CameraSource(spec.cameraId)
            }
        }
        val sizes = if (automatic) {
            val votes = sources.mapNotNull { (id, source) ->
                if (id in ids) async { source.sizes(manager) } else null
            }.awaitAll()
            val support = mutableMapOf<Size, Int>()
            for (outputs in votes) for (size in outputs) {
                if (size.width > 0 && size.height > 0) support[size] = (support[size] ?: 0) + 1
            }
            support.keys.sortedWith(
                compareByDescending<Size> { support.getValue(it) }
                    .thenByDescending { it.width.toLong() * it.height }
                    .thenByDescending { it.width },
            )
        } else null
        CameraLayout(specs, sources, sizes)
    }

    private fun cameraIds(manager: CameraManager): Array<out String> = try {
        manager.cameraIdList
    } catch (error: CameraAccessException) {
        AppLog.e(TAG, "read cameraIdList failed", error)
        emptyArray()
    } catch (error: RuntimeException) {
        AppLog.e(TAG, "read cameraIdList failed", error)
        emptyArray()
    }
}

/** One successful characteristics query per physical ID, shared by size selection and input opens.
 * Explicit resolutions skip discovery and load on first open. A failed query is retryable. */
internal class CameraSource(private val id: String) {
    private val query = Mutex()
    private var cached: Streams? = null

    private class Streams(camera: CameraCharacteristics) {
        val map = camera.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val ranges = camera.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        val outputs = CaptureFormat.entries.map { map?.getOutputSizes(it.code) }
    }

    private suspend fun streams(manager: CameraManager) = query.withLock {
        cached ?: Streams(manager.getCameraCharacteristics(id)).also { cached = it }
    }

    suspend fun sizes(manager: CameraManager): Set<Size> = try {
        val streams = streams(manager)
        // A size advertised in both formats counts once for this camera.
        buildSet { for (sizes in streams.outputs) if (sizes != null) addAll(sizes) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: CameraAccessException) {
        AppLog.e(TAG, "read supported sizes failed camera=$id", error)
        emptySet()
    } catch (error: RuntimeException) {
        AppLog.e(TAG, "read supported sizes failed camera=$id", error)
        emptySet()
    }

    suspend fun inputs(manager: CameraManager, size: Size, timedOut: CaptureFormat?): List<CapturePlan> {
        val streams = streams(manager)
        val map = streams.map ?: return emptyList()
        return capturePlans(id, size.width, size.height, streams.ranges, { it.lower }, { it.upper }, timedOut) { format ->
            if (streams.outputs[format.ordinal]?.contains(size) != true) return@capturePlans null
            try {
                map.getOutputMinFrameDuration(format.code, size)
            } catch (error: IllegalArgumentException) {
                AppLog.w(TAG, "No frame duration for camera=$id size=$size format=$format", error)
                0L
            }
        }
    }
}
