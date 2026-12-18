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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class CameraSlot(
    val index: Int,
    val spec: CameraSpec,
    private val compositor: NativeCompositor,
    private val source: CameraSource,
    private val wake: () -> Unit,
) {
    private var transition: Job? = null
    private var camera = 0L
    val monitor = InputMonitor()
    private var activePlan: CapturePlan? = null
    private var timedOut: CaptureFormat? = null
    val live get() = monitor.live
    val fps get() = monitor.fps
    val rateHint get() = monitor.rateHint(activePlan?.rateHint ?: 0)
    var unsupportedSize: Size? = null
        private set

    fun nextDeadlineMs(): Long = when {
        transition?.isCompleted == false || unsupportedSize != null || live -> Long.MAX_VALUE
        camera == 0L -> monitor.retryAt
        else -> monitor.deadlineMs
    }

    private fun transition(control: CoroutineScope, action: suspend () -> Unit) {
        transition = control.launch { action() }.also { job ->
            job.invokeOnCompletion { cause -> if (cause == null) wake() }
        }
    }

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
                if (change == InputChange.FirstFrameTimeout) timedOut = activePlan?.format
                transition(control) { releaseCamera() }
            } else if (firstFrame && monitor.live) {
                AppLog.perf(TAG, "firstFrame", now - monitor.openedAt, "${spec.name}/${spec.cameraId}")
            }
            return change
        }
        // A different size or camera mapping creates a fresh slot. Retrying the same
        // unsupported stream configuration cannot make it available.
        if (requestedSize != unsupportedSize && monitor.mayOpen(now)) {
            transition(control) {
                open(manager, requestedSize)
                val finishedAt = SystemClock.uptimeMillis()
                if (camera != 0L) monitor.opened(finishedAt, latched)
                else if (unsupportedSize == null) monitor.failed(finishedAt)
            }
        }
        return null
    }

    private suspend fun open(manager: CameraManager, requestedSize: Size) {
        val plans = try {
            withContext(hardware) { source.inputs(manager, requestedSize, timedOut) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: CameraAccessException) {
            AppLog.w(TAG, "Camera2 query failed ${spec.name}/${spec.cameraId} reason=${error.reason}: ${error.message}")
            return
        } catch (error: RuntimeException) {
            AppLog.w(TAG, "Cannot query ${spec.name}/${spec.cameraId}: ${error.message}")
            return
        }
        if (plans.isEmpty()) {
            unsupportedSize = requestedSize
            AppLog.w(TAG, "${spec.name}/${spec.cameraId} does not support $requestedSize")
            return
        }
        unsupportedSize = null
        val openStartedMs = SystemClock.elapsedRealtime()
        try {
            val opened = withContext(hardware) {
                plans.firstOrNull { plan ->
                    ensureActive()
                    // Store ownership before the cancellable dispatch back. close() joins this job.
                    camera = compositor.openCameraInput(index, plan)
                    if (camera == 0L) AppLog.w(TAG, "Cannot open ${spec.name} $plan: ${compositor.lastError()}")
                    camera != 0L
                }
            } ?: return
            activePlan = opened
            AppLog.perf(TAG, "openCamera", SystemClock.elapsedRealtime() - openStartedMs, "${spec.name} $opened")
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
            activePlan = null
            withContext(hardware) { compositor.closeCameraInput(index, active) }
        }
    }

    private companion object {
        const val TAG = "CameraSlot"
        val hardware = MediaParallelism.cameraIo
    }
}
