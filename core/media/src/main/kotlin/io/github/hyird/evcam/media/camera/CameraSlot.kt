package io.github.hyird.evcam.media.camera

import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraManager
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import io.github.hyird.evcam.domain.camera.CameraSpec
import io.github.hyird.evcam.media.jni.GlesNative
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
    private val signalLock = Any()
    private var texture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var camera = 0L
    private val monitor = InputMonitor()
    private var advertisedFps = 0
    val live get() = monitor.live
    val fps get() = monitor.fps
    val rateHint get() = monitor.rateHint(advertisedFps)
    var unsupportedSize: Size? = null
        private set

    // Polling never joins a slow HAL. Slots share the serialized control dispatcher for
    // compositor calls, but issue independent device queries, opens and closes in parallel.
    fun poll(control: CoroutineScope, manager: CameraManager, requestedSize: Size, metrics: NativeMetricsSnapshot, now: Long) {
        if (transition?.isCompleted == false) return
        val latched = metrics.latched(index)
        if (camera != 0L) {
            if (!monitor.stalled(now, metrics.online(index), latched)) return
            AppLog.w(TAG, "No fresh frames: ${spec.name}/${spec.cameraId}")
            monitor.failed(now)
            transition = control.launch { releaseCamera() }
        } else if (monitor.mayOpen(now)) {
            transition = control.launch {
                open(manager, requestedSize)
                val finishedAt = SystemClock.elapsedRealtime()
                if (camera != 0L) monitor.opened(finishedAt, latched) else monitor.failed(finishedAt)
            }
        }
    }

    private suspend fun open(manager: CameraManager, requestedSize: Size) {
        val inputConfig = try {
            withContext(hardware) { CameraDeviceCapabilities.input(manager, spec.cameraId, requestedSize) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: CameraAccessException) {
            AppLog.w(TAG, "Cannot access ${spec.name}/${spec.cameraId}: ${error.message}")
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
        val id = compositor.createTexture(index)
        if (id == 0) {
            AppLog.e(TAG, "Cannot create ${spec.name} input: ${compositor.lastError()}")
            return
        }
        try {
            val input = SurfaceTexture(id)
            synchronized(signalLock) { texture = input }
            input.setDefaultBufferSize(requestedSize.width, requestedSize.height)
            if (!compositor.bindInput(index, input)) {
                AppLog.e(TAG, "Cannot bind ${spec.name} input: ${compositor.lastError()}")
                return
            }
            input.setOnFrameAvailableListener({ source ->
                synchronized(signalLock) {
                    if (source === texture) compositor.signalFrame(index)
                }
            }, compositor.frameHandler)
            val output = Surface(input)
            surface = output
            withContext(hardware) {
                // Record ownership before the cancellable dispatch back. close() joins
                // this job and must see even a handle returned during cancellation.
                camera = GlesNative.openCamera(spec.cameraId, output, inputConfig.minFps, inputConfig.maxFps)
                if (camera == 0L) AppLog.e(TAG, "Cannot open ${spec.name}/${spec.cameraId}: ${GlesNative.getLastError()}")
            }
            if (camera != 0L) advertisedFps = inputConfig.rateHint
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: RuntimeException) {
            AppLog.e(TAG, "Cannot prepare ${spec.name}/${spec.cameraId}", error)
        } finally {
            if (camera == 0L) closeInput()
        }
    }

    suspend fun close() {
        transition?.cancelAndJoin()
        transition = null
        releaseCamera()
    }

    private suspend fun releaseCamera() {
        if (camera == 0L) return
        withContext(NonCancellable) {
            withContext(hardware) { GlesNative.closeCamera(camera) }
            camera = 0L
            closeInput()
        }
    }

    private fun closeInput() {
        // Wait for any in-flight signal before freeing the texture or the native owner.
        val input = synchronized(signalLock) { texture.also { texture = null } }
        input?.setOnFrameAvailableListener(null)
        compositor.destroyInput(index)
        surface?.release()
        surface = null
        input?.release()
        advertisedFps = 0
    }

    private companion object {
        const val TAG = "CameraSlot"
        val hardware = MediaParallelism.cameraIo
    }
}
