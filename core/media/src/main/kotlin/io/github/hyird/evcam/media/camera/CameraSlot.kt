package io.github.hyird.evcam.media.camera

import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraManager
import android.os.SystemClock
import android.util.Size
import io.github.hyird.evcam.domain.camera.CameraSpec
import io.github.hyird.evcam.media.jni.NativeCompositor
import io.github.hyird.evcam.media.jni.NativeMetricsSnapshot
import io.github.hyird.evcam.platform.concurrent.MediaParallelism
import io.github.hyird.evcam.platform.log.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class CameraSlot(
    val index: Int,
    val spec: CameraSpec,
    private val compositor: NativeCompositor,
) {
    private var transition: Job? = null
    private var camera = 0L
    val monitor = InputMonitor()
    private var advertisedFps = 0
    val live get() = monitor.live
    val fps get() = monitor.fps
    val rateHint get() = monitor.rateHint(advertisedFps)
    var unsupportedSize: Size? = null
        private set

    // Polling never joins a slow HAL. Independent camera opens and closes run on cameraIo.
    fun poll(
        control: CoroutineScope, manager: CameraManager, requestedSize: Size, metrics: NativeMetricsSnapshot, now: Long,
    ): InputChange? {
        if (transition?.isCompleted == false) return null
        val latched = metrics.latched(index)
        if (camera != 0L) {
            val firstFrame = !monitor.live && !monitor.confirming
            val change = monitor.observe(now, metrics.online(index), latched)
            if (change == InputChange.Reconnect || change == InputChange.FirstFrameTimeout) {
                transition = control.launch { releaseCamera() }
            } else if (firstFrame && monitor.live) {
                AppLog.perf(TAG, "firstFrame", now - monitor.openedAt, "${spec.name}/${spec.cameraId}")
            }
            return change
        }
        // A different size or camera mapping creates a fresh slot. Retrying the same
        // unsupported stream configuration cannot make it available.
        if (requestedSize != unsupportedSize && monitor.mayOpen(now)) {
            transition = control.launch {
                open(manager, requestedSize)
                val finishedAt = SystemClock.uptimeMillis()
                if (camera != 0L) monitor.opened(finishedAt, latched)
                else if (unsupportedSize == null) monitor.failed(finishedAt)
            }
        }
        return null
    }

    private suspend fun open(manager: CameraManager, requestedSize: Size) {
        val inputConfig = try {
            withContext(hardware) { CameraDeviceCapabilities.input(manager, spec.cameraId, requestedSize) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: CameraAccessException) {
            AppLog.w(TAG, "Camera2 query failed ${spec.name}/${spec.cameraId} reason=${error.reason}: ${error.message}")
            return
        } catch (error: RuntimeException) {
            AppLog.w(TAG, "Cannot query ${spec.name}/${spec.cameraId}: ${error.message}")
            return
        }
        if (inputConfig == null) {
            unsupportedSize = requestedSize
            AppLog.w(TAG, "${spec.name}/${spec.cameraId} does not support $requestedSize")
            return
        }
        unsupportedSize = null
        val openStartedMs = SystemClock.elapsedRealtime()
        try {
            withContext(hardware) {
                // Record ownership before the cancellable dispatch back. close() joins
                // this job and must see even a handle returned during cancellation.
                camera = compositor.openCameraInput(
                    index,
                    spec.cameraId,
                    requestedSize.width,
                    requestedSize.height,
                    inputConfig.minFps,
                    inputConfig.maxFps,
                )
                if (camera == 0L) {
                    AppLog.e(TAG, "Cannot open ${spec.name}/${spec.cameraId}: ${compositor.lastError()}")
                }
            }
            if (camera != 0L) {
                advertisedFps = inputConfig.rateHint
                AppLog.perf(
                    TAG,
                    "openCamera",
                    SystemClock.elapsedRealtime() - openStartedMs,
                    "${spec.name}/${spec.cameraId} size=$requestedSize fps=${inputConfig.minFps}-${inputConfig.maxFps}",
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: RuntimeException) {
            AppLog.e(TAG, "Cannot prepare ${spec.name}/${spec.cameraId}", error)
        }
    }

    suspend fun close() {
        transition?.cancelAndJoin()
        transition = null
        releaseCamera()
    }

    private suspend fun releaseCamera() {
        val active = camera
        if (active == 0L) return
        withContext(NonCancellable) {
            camera = 0L
            advertisedFps = 0
            withContext(hardware) { compositor.closeCameraInput(index, active) }
        }
    }

    private companion object {
        const val TAG = "CameraSlot"
        val hardware = MediaParallelism.cameraIo
    }
}
