package io.github.hyird.evcam.media.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import io.github.hyird.evcam.domain.camera.CAMERA_SLOT_COUNT
import io.github.hyird.evcam.domain.camera.CameraSpec
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.media.jni.NativeCompositor
import io.github.hyird.evcam.media.jni.NativeMetricsSnapshot
import io.github.hyird.evcam.platform.concurrent.MediaParallelism
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.RecordingConfig
import io.github.hyird.evcam.platform.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** The service owns the main scope. Only the control coroutine and its slot jobs borrow the JNI owner. */
class CameraEngine(
    context: Context,
    private val scope: CoroutineScope,
    private val onStatus: (CameraSnapshot) -> Unit,
) : AutoCloseable {
    private val app = context.applicationContext
    private val mailbox = CameraMailbox()
    @Volatile private var preview: PreviewSnapshot? = null

    private val manager by lazy(LazyThreadSafetyMode.NONE) { requireNotNull(app.getSystemService(CameraManager::class.java)) }
    private val outputs = PreviewOutputs()
    private var mainLease = 0L
    private var pipeline: Pipeline? = null
    private var allowed = false
    private var requested = false
    private var lastStatus: CameraSnapshot? = null
    private var nextPoll = Long.MAX_VALUE
    private enum class Change { LENSES, CAMERAS, RECORDING, STORAGE, VISIBILITY, RECORDING_READY }
    private data class CorrectionKey(val secondary: Boolean, val index: Int)

    // Service recreation may race a previous generation's asynchronous drain. Don't open a
    // second HAL session or initialize a new EGL display before that generation has retired.
    private val worker = scope.launch(Dispatchers.IO.limitedParallelism(1)) {
        devices.withPermit {
            try {
                launch {
                    RecordingAccess.lifetime.completion.collect {
                        mailbox.send(Change.RECORDING_READY) { nextPoll = 0 }
                    }
                }
                while (isActive) {
                    val wait = if (nextPoll == Long.MAX_VALUE) Long.MAX_VALUE else nextPoll - SystemClock.elapsedRealtime()
                    if (wait > 0) mailbox.receive(wait)
                    ensureActive()
                    if (SystemClock.elapsedRealtime() >= nextPoll) reconcile(this)
                }
            } finally {
                releasePipeline()
            }
        }
    }

    private fun enqueue(key: Any? = null, action: suspend () -> Unit): Boolean {
        if (!worker.isActive) return false
        mailbox.send(key, action)
        return true
    }

    fun setCameraAccessAllowed(value: Boolean) {
        enqueue {
            if (allowed != value) AppLog.i(TAG, "cameraAccessAllowed=$value")
            allowed = value
            if (!value) releasePipeline()
            nextPoll = 0
        }
    }

    fun setRecordingRequested(value: Boolean) {
        enqueue {
            if (requested == value) return@enqueue
            AppLog.i(TAG, "recordingRequested=$value")
            requested = value
            if (!value) pipeline?.recorder?.stop()
            nextPoll = 0
        }
    }

    fun applyFisheyeSettings(configuration: SettingsSnapshot.Fisheye? = null) {
        enqueue(Change.LENSES) { pipeline?.configureLenses(configuration ?: SettingsRepository.fisheyeConfig(app)) }
    }

    fun reloadCameras() {
        enqueue(Change.CAMERAS) {
            pipeline?.remap()
            nextPoll = 0
        }
    }

    fun reloadRecording() {
        enqueue(Change.RECORDING) {
            val current = pipeline ?: return@enqueue
            val next = CameraDeviceCapabilities.resolveRecordingConfig(app)
            if (current.config.size != next.size) {
                AppLog.i(TAG, "Recording resolution changed: ${current.config.size}->${next.size}, rebuilding pipeline")
                releasePipeline()
                openPipeline(current.control, next)
            } else {
                if (current.config.codec != next.codec) {
                    AppLog.i(TAG, "Recording codec changed: ${current.config.codec}->${next.codec}")
                    current.recorder.stop()
                }
                current.config = next
                current.recorder.settingsChanged()
            }
            nextPoll = 0
        }
    }

    fun reloadStorage(ejectedRoot: String? = null) {
        // A later mount/settings refresh must never suppress an earlier eject.
        enqueue(if (ejectedRoot == null) Change.STORAGE else null) {
            pipeline?.recorder?.storageChanged(ejectedRoot)
            nextPoll = 0
        }
    }

    fun setMainPreviewVisible(visible: Boolean) { enqueue(Change.VISIBILITY) { outputs.setVisible(visible) } }
    fun attachCompositePreviewSurface(surface: Surface): Long {
        val lease = ++mainLease
        return if (enqueue { outputs.attachMain(surface, lease) }) lease else 0L
    }

    fun detachCompositePreviewSurface(lease: Long) { enqueue { outputs.detachMain(lease) } }

    // Acceptance transfers a lease, not the Surface. Recheck validity at EGL binding time.
    fun attachPreviewSurface(
        index: Int,
        surface: Surface,
        blindSpot: Boolean,
        correction: BlindSpotCorrection? = null,
    ): Boolean =
        index in 0 until CAMERA_SLOT_COUNT && surface.isValid &&
            enqueue { outputs.set(index, surface, blindSpot = blindSpot, secondary = false, correction = correction) }

    fun detachPreviewSurface(index: Int) { enqueue { outputs.set(index, null, secondary = false) } }

    fun setPrimaryPreviewCorrection(index: Int, value: BlindSpotCorrection): Boolean =
        index in 0 until CAMERA_SLOT_COUNT &&
            enqueue(CorrectionKey(secondary = false, index = index)) { outputs.correct(index, secondary = false, value) }

    fun attachSecondaryPreviewSurface(
        index: Int,
        surface: Surface,
        rotation: Int,
        correction: BlindSpotCorrection? = null,
    ): Boolean =
        index in 0 until CAMERA_SLOT_COUNT && surface.isValid &&
            enqueue {
                outputs.set(
                    index,
                    surface,
                    blindSpot = true,
                    secondary = true,
                    rotation = rotation,
                    correction = correction,
                )
            }

    fun detachSecondaryPreviewSurface(index: Int): Boolean = enqueue { outputs.set(index, null, secondary = true) }

    fun setSecondaryPreviewCorrection(index: Int, value: BlindSpotCorrection): Boolean =
        index in 0 until CAMERA_SLOT_COUNT &&
            enqueue(CorrectionKey(secondary = true, index = index)) { outputs.correct(index, secondary = true, value) }

    fun previewIndexForPosition(position: String): Int? = cameraPositions.indexOf(position).takeIf { it >= 0 }
    fun previewDescription(index: Int): String = preview?.descriptions?.getOrNull(index) ?: "未知镜头"
    fun previewInputSize(index: Int): Size? = if (index in 0 until CAMERA_SLOT_COUNT) preview?.size else null
    fun previewRenderedFrames(index: Int): Long = preview?.frames?.getOrNull(index) ?: 0L
    fun compositePreviewSizeLabel(): String = preview?.sizeLabel ?: "--×--"
    fun compositePreviewRenderedFrames(): Long = preview?.composite ?: 0L
    fun compositePreviewFpsMilli(): Long = preview?.fpsMilli ?: 0L

    private fun publish(snapshot: CameraSnapshot) {
        val completion = RecordingAccess.lifetime.completion.value
        val status = if (completion == null) snapshot else snapshot.copy(completion = completion)
        if (lastStatus == status) return
        lastStatus = status
        scope.launch { if (worker.isActive) onStatus(status) }
    }

    private suspend fun openPipeline(control: CoroutineScope, config: RecordingConfig? = null) = coroutineScope {
        val startedMs = SystemClock.elapsedRealtime()
        // Hardware capabilities, mapping and EGL setup are independent cold-start work.
        val settings = if (config == null) async(MediaParallelism.cameraIo) {
            CameraDeviceCapabilities.resolveRecordingConfig(app)
        } else null
        val specs = async(MediaParallelism.cameraIo) { cameraSpecs(app, manager) }
        val native = NativeCompositor()
        try {
            if (native.isAvailable) {
                val resolvedConfig = config ?: requireNotNull(settings).await()
                val resolvedSpecs = specs.await()
                pipeline = Pipeline(control, resolvedConfig, native, resolvedSpecs)
                AppLog.perf(
                    TAG,
                    "openPipeline",
                    SystemClock.elapsedRealtime() - startedMs,
                    "size=${resolvedConfig.size.width}x${resolvedConfig.size.height} codec=${resolvedConfig.codec} cameras=${resolvedSpecs.joinToString(",") { "${it.name}:${it.cameraId}" }}",
                )
            } else AppLog.e(TAG, "Cannot initialize compositor: ${native.lastError()}")
        } finally {
            if (pipeline == null) native.close()
        }
    }

    private suspend fun reconcile(control: CoroutineScope) {
        if (!allowed) {
            nextPoll = Long.MAX_VALUE
            publishOffline(CameraUnavailable.DISPLAY_OFF)
            return
        }
        val granted = app.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!granted) releasePipeline()
        else if (pipeline == null) openPipeline(control)
        val current = pipeline
        val interval = if (current == null) {
            val reason = if (granted) CameraUnavailable.INIT_FAILED else CameraUnavailable.NO_PERMISSION
            publishOffline(reason)
            3_000L
        } else {
            val readStarted = SystemClock.uptimeMillis()
            val metrics = current.native.metrics()
            if (metrics.terminal) {
                AppLog.e(TAG, "Render loop terminated; retiring pipeline before reconnect")
                releasePipeline()
                publishOffline(CameraUnavailable.INIT_FAILED)
                1_000L
            } else {
                current.poll(metrics, readStarted)
                if (requested) 250L else 500L
            }
        }
        nextPoll = SystemClock.elapsedRealtime() + interval
    }

    private fun publishOffline(reason: CameraUnavailable) {
        val offline = CameraSnapshot.offline(reason, requested)
        val retiring = RecordingAccess.lifetime.retiring
        publish(if (retiring != null) offline.copy(phase = retiring) else offline)
    }

    private suspend fun releasePipeline() {
        val current = pipeline ?: return
        val startedMs = SystemClock.elapsedRealtime()
        preview = null
        pipeline = null
        outputs.bind(null)
        var slotsMs = 0L
        var inputsMs = 0L
        var nativeMs = 0L
        var inputsTimedOut = false
        withContext(NonCancellable) {
            current.recorder.stop()
            val t0 = SystemClock.elapsedRealtime()
            coroutineScope { for (slot in current.slots) launch { slot.close() } }
            val t1 = SystemClock.elapsedRealtime()
            slotsMs = t1 - t0
            current.recorder.awaitInputsReleased {
                inputsTimedOut = true
                AppLog.w(TAG, "Encoder still owns recording inputs after ${SystemClock.elapsedRealtime() - t1}ms; deferring EGL shutdown")
            }
            val t2 = SystemClock.elapsedRealtime()
            inputsMs = t2 - t1
            current.native.close()
            nativeMs = SystemClock.elapsedRealtime() - t2
        }
        val totalMs = SystemClock.elapsedRealtime() - startedMs
        AppLog.perf(TAG, "releasePipeline", totalMs, "slots=${slotsMs}ms inputs=${inputsMs}ms native=${nativeMs}ms timeout=$inputsTimedOut")
    }

    override fun close() = worker.cancel()

    private inner class Pipeline(
        val control: CoroutineScope,
        var config: RecordingConfig,
        val native: NativeCompositor,
        specs: List<CameraSpec>,
    ) {
        val recorder = CameraRecordingController(app, native, control) {
            enqueue(Change.RECORDING_READY) { nextPoll = 0 }
        }
        val slots = specs.mapIndexedTo(ArrayList()) { i, spec -> CameraSlot(i, spec, native) }
        private val sizeLabel = "${config.size.width}×${config.size.height}"
        private var descriptions = descriptions()
        private var nextReport = 0L
        private val inputs = InputBatch()
        private var lastPollUptime = -1L
        private var lastPollElapsed = 0L
        private var nextGapReport = 0L
        private var liveMask = 0
        private var lastNotice: RecordingNotice? = null

        init {
            configureLenses(SettingsRepository.fisheyeConfig(app))
            outputs.bind(native)
        }

        private fun descriptions() = Array(slots.size) { i -> slots[i].spec.let { "${it.label}/${it.cameraId}" } }

        fun configureLenses(lenses: SettingsSnapshot.Fisheye) {
            if (!native.configure(lenses)) AppLog.e(TAG, "Lens configuration failed: ${native.lastError()}")
        }

        suspend fun remap() {
            val next = withContext(MediaParallelism.cameraIo) { cameraSpecs(app, manager) }
            var changed = 0
            coroutineScope {
                for (i in slots.indices) if (slots[i].spec != next[i]) {
                    changed++
                    launch {
                        slots[i].close()
                        slots[i] = CameraSlot(i, next[i], native)
                    }
                }
            }
            if (changed > 0) {
                AppLog.i(TAG, "Remapped $changed camera slot(s): ${next.joinToString(",") { "${it.name}:${it.cameraId}" }}")
            }
            descriptions = descriptions()
            nextReport = 0
        }

        private fun pollInputs(metrics: NativeMetricsSnapshot, elapsed: Long, readStarted: Long) {
            val now = SystemClock.uptimeMillis()
            val gap = if (lastPollUptime < 0) 0L else now - lastPollUptime
            val sleep = if (lastPollUptime < 0) 0L else (elapsed - lastPollElapsed - gap).coerceAtLeast(0L)
            lastPollUptime = now
            lastPollElapsed = elapsed
            inputs.reset()
            var changes: StringBuilder? = null
            var warning = false
            for (slot in slots) {
                val change = slot.poll(control, manager, config.size, metrics, now)
                inputs.include(slot.index, slot.monitor, now)
                if (change == null) continue
                if (changes == null) changes = StringBuilder()
                if (change !is InputChange.Recovered) warning = true
                changes.append(' ').append(slot.spec.name).append('/').append(slot.spec.cameraId).append(':')
                if (change == InputChange.Expired) changes.append("No fresh frames")
                else changes.append(change)
                if (change == InputChange.Reconnect || change == InputChange.FirstFrameTimeout) {
                    changes.append(" retryInMs=").append((slot.monitor.retryAt - now).coerceAtLeast(0))
                }
            }
            // Summarize the same borrowed snapshot before the recorder can replace it.
            val slow = gap >= 1_500L || now - readStarted >= 1_000L || sleep >= 1_500L
            if (changes == null && (!slow || now < nextGapReport)) return
            if (slow) nextGapReport = now + 30_000L
            val frames = slots.joinToString(" ") { slot ->
                val seen = slot.monitor.lastFrameSeenAt
                val age = if (seen < 0) -1L else now - seen
                "${slot.spec.name}/${slot.spec.cameraId}:${metrics.latched(slot.index)}/$age"
            }
            val stats = metrics.recording()
            val message = "Inputs${changes ?: ""} uptimeMs=$now pollGapMs=$gap readMs=${now - readStarted} sleepMs=$sleep " +
                "native=0x${metrics.onlineMask.toString(16)} live=0x${liveMask.toString(16)}->0x${inputs.liveMask.toString(16)} " +
                "confirming=0x${inputs.confirmingMask.toString(16)} expired1s=0x${inputs.recentExpiredMask.toString(16)} " +
                "latched/lastSeenAgeMs=[$frames] recording=${recorder.phase} active=${metrics.active} fault=${metrics.fault} " +
                "mux=${stats.muxStage} requested/rendered/written=${stats.requestedFrames}/${stats.renderedFrames}/${stats.writtenSamples}"
            if (warning || slow) AppLog.w(TAG, message) else AppLog.i(TAG, message)
        }

        suspend fun poll(metrics: NativeMetricsSnapshot, readStarted: Long) {
            val now = SystemClock.elapsedRealtime()
            outputs.observe(metrics, now)
            pollInputs(metrics, now, readStarted)
            preview = PreviewSnapshot(
                sizeLabel,
                descriptions,
                config.size,
                LongArray(slots.size) { if (outputs.ready(it)) metrics.previewFrames(it) else 0L },
                metrics.compositeFrames,
                metrics.compositeFpsMilli,
            )
            if (requested) {
                if (!inputs.deferDrain(metrics.active)) recorder.poll(config, slots, metrics, now)
            }
            if (now >= nextReport || lastStatus?.previewLease != outputs.readyLease || inputs.liveMask != liveMask ||
                lastStatus?.phase != recorder.phase || lastNotice != recorder.notice ||
                lastStatus?.completion != RecordingAccess.lifetime.completion.value
            ) {
                RecordingAccess.reportDestination(recorder.destinationState())
                liveMask = inputs.liveMask
                lastNotice = recorder.notice
                nextReport = now + 500L
                publish(
                    cameraStatus(
                        slots = slots,
                        recorder = recorder,
                        now = now,
                        compositeSizeLabel = sizeLabel,
                        compositeFrames = metrics.compositeFrames,
                        compositeFpsMilli = metrics.compositeFpsMilli,
                        previewLease = outputs.readyLease,
                    ),
                )
            }
        }
    }

    private class PreviewSnapshot(
        val sizeLabel: String,
        val descriptions: Array<String>,
        val size: Size,
        val frames: LongArray,
        val composite: Long,
        val fpsMilli: Long,
    )

    private companion object {
        const val TAG = "CameraEngine"
        val devices = Semaphore(1)
    }
}
