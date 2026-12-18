package io.github.hyird.evcam.media.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import io.github.hyird.evcam.domain.camera.CAMERA_SLOT_COUNT
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.media.jni.NativeCompositor
import io.github.hyird.evcam.media.jni.NativeMetricsSnapshot
import io.github.hyird.evcam.platform.log.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** The service owns the main scope. Only the control coroutine and its slot jobs borrow the JNI owner. */
class CameraEngine(
    context: Context,
    private val scope: CoroutineScope,
    private val resources: MediaResources,
    private val settings: StateFlow<SettingsSnapshot.All>,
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
    private val recording = resources.recording
    private var resolving: Deferred<PipelineConfig>? = null
    private var nextCheck = Long.MAX_VALUE
    private enum class Change { STORAGE, VISIBILITY, SNAPSHOT }
    private data class CorrectionKey(val secondary: Boolean, val index: Int)

    // Service recreation may race a previous generation's asynchronous drain. Don't open a
    // second HAL session or initialize a new EGL display before that generation has retired.
    private val worker = scope.launch(Dispatchers.IO.limitedParallelism(1), start = CoroutineStart.LAZY) {
        resources.devices.withPermit {
            try {
                launch { recording.lifetime.changes.collect { wake() } }
                launch {
                    settings.distinctUntilChanged { a, b -> a.samePipelineSettings(b) }.collect { wake() }
                }
                while (isActive) {
                    val wait = if (nextCheck == Long.MAX_VALUE) Long.MAX_VALUE else nextCheck - SystemClock.elapsedRealtime()
                    mailbox.receive(wait)
                    ensureActive()
                    if (SystemClock.elapsedRealtime() >= nextCheck) nextCheck = reconcile(this)
                }
            } finally {
                releasePipeline()
            }
        }
    }

    init { worker.start() }

    // Wakes carry no state or handle. An edge from a retired owner can only cause a fresh read.
    private fun wake() {
        enqueue(Change.SNAPSHOT) { nextCheck = 0 }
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
            nextCheck = 0
        }
    }

    fun setRecordingRequested(value: Boolean) {
        enqueue {
            if (requested == value) return@enqueue
            AppLog.i(TAG, "recordingRequested=$value")
            requested = value
            if (!value) pipeline?.recorder?.stop()
            nextCheck = 0
        }
    }

    fun reloadStorage(ejectedRoot: String?) {
        // A later mount must never suppress an earlier eject.
        enqueue(if (ejectedRoot == null) Change.STORAGE else null) {
            pipeline?.recorder?.storageChanged(ejectedRoot)
            nextCheck = 0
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
        val completion = recording.lifetime.completion.value
        val status = if (completion == null) snapshot else snapshot.copy(completion = completion)
        if (lastStatus == status) return
        lastStatus = status
        scope.launch { if (worker.isActive) onStatus(status) }
    }

    private fun openPipeline(control: CoroutineScope, config: PipelineConfig) {
        val startedMs = SystemClock.elapsedRealtime()
        val native = NativeCompositor()
        try {
            if (!native.isAvailable) {
                AppLog.e(TAG, "Cannot initialize compositor: ${native.lastError()}")
                return
            }
            if (!config.matches(settings.value)) return
            native.subscribe(::wake)
            pipeline = Pipeline(control, config, native)
            AppLog.perf(
                TAG, "openPipeline", SystemClock.elapsedRealtime() - startedMs,
                "size=${config.recording.size} codec=${config.recording.codec} cameras=${config.specs.joinToString(",") { "${it.name}:${it.cameraId}" }}",
            )
        } finally {
            if (pipeline == null) native.close()
        }
    }

    // At most one HAL lookup. While it suspends, stop, eject and lease commands remain executable.
    private suspend fun configure(control: CoroutineScope) {
        val current = pipeline
        val snapshot = settings.value
        val previous = current?.config
        val lookup = resolving ?: run {
            if (previous?.matches(snapshot) == true) return
            control.async(start = CoroutineStart.UNDISPATCHED) {
                var resolved = PipelineConfig.resolve(manager, snapshot, previous)
                // A slider may move during a HAL query. Reuse the discovered capabilities
                // but never execute an intermediate plan or mix it with a newer revision.
                while (true) {
                    ensureActive()
                    val latest = settings.value
                    if (resolved.matches(latest)) break
                    resolved = PipelineConfig.resolve(manager, latest, resolved)
                }
                resolved
            }.also { job ->
                resolving = job
                if (!job.isCompleted) job.invokeOnCompletion { if (it == null) wake() }
            }
        }
        if (!lookup.isCompleted) return
        resolving = null
        val next = lookup.await()
        if (!next.matches(settings.value)) {
            wake()
            return
        }
        if (current != null) {
            val plan = next.planFrom(current.config)
            if (!plan.rebuild) {
                current.apply(next, plan)
                return
            }
            AppLog.i(TAG, "Recording resolution changed: ${current.config.recording.size}->${next.recording.size}")
            releasePipeline()
        }
        if (next.matches(settings.value)) openPipeline(control, next)
    }

    private suspend fun reconcile(control: CoroutineScope): Long {
        if (!allowed) {
            publishOffline(CameraUnavailable.DISPLAY_OFF)
            return Long.MAX_VALUE
        }
        if (app.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            releasePipeline()
            publishOffline(CameraUnavailable.NO_PERMISSION)
            return SystemClock.elapsedRealtime() + INIT_RETRY_MS
        }
        configure(control)
        val current = pipeline
        if (current == null) {
            if (resolving != null) return Long.MAX_VALUE
            publishOffline(CameraUnavailable.INIT_FAILED)
            return SystemClock.elapsedRealtime() + INIT_RETRY_MS
        }
        val readStarted = SystemClock.uptimeMillis()
        val metrics = current.native.metrics()
        if (metrics.terminal) {
            AppLog.e(TAG, "Render loop terminated; retiring pipeline before reconnect")
            releasePipeline()
            publishOffline(CameraUnavailable.INIT_FAILED)
            return SystemClock.elapsedRealtime() + WATCHDOG_MS
        }
        return current.poll(metrics, readStarted)
    }

    private fun publishOffline(reason: CameraUnavailable) {
        val offline = CameraSnapshot.offline(reason, requested)
        val retiring = recording.lifetime.retiring
        publish(if (retiring != null) offline.copy(phase = retiring) else offline)
    }

    private suspend fun releasePipeline() {
        resolving?.cancel()
        resolving = null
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
        var config: PipelineConfig,
        val native: NativeCompositor,
    ) {
        val recorder = CameraRecordingController(app, native, control, resources, config.storage, ::wake)
        val slots = MutableList(config.specs.size) { config.slot(it, native, ::wake) }
        private val size = config.recording.size
        private val sizeLabel = "${size.width}×${size.height}"
        private var descriptions = descriptions()
        private val inputs = InputBatch()
        private var lastPollUptime = -1L
        private var lastPollElapsed = 0L
        private var nextGapReport = 0L
        private var liveMask = 0

        init {
            configureLenses(config.fisheye)
            outputs.bind(native)
        }

        private fun descriptions() = Array(slots.size) { i -> slots[i].spec.let { "${it.label}/${it.cameraId}" } }

        private fun configureLenses(lenses: SettingsSnapshot.Fisheye) {
            if (!native.configure(lenses)) AppLog.e(TAG, "Lens configuration failed: ${native.lastError()}")
        }

        suspend fun apply(next: PipelineConfig, plan: PipelinePlan) {
            if (plan.restartRecording) recorder.stop()
            if (plan.storage) recorder.applyStorage(next.storage)
            if (plan.nextSegment) recorder.settingsChanged()
            if (plan.lenses) configureLenses(next.fisheye)
            if (slots.indices.any(plan::replaceInput)) {
                coroutineScope {
                    for (i in slots.indices) if (plan.replaceInput(i)) launch { slots[i].close() }
                }
                for (i in slots.indices) if (plan.replaceInput(i)) slots[i] = next.slot(i, native, ::wake)
                descriptions = descriptions()
            }
            config = next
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
                val change = slot.poll(control, manager, size, metrics, now)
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

        suspend fun poll(metrics: NativeMetricsSnapshot, readStarted: Long): Long {
            val now = SystemClock.elapsedRealtime()
            outputs.observe(metrics, now)
            pollInputs(metrics, now, readStarted)
            liveMask = inputs.liveMask
            preview = PreviewSnapshot(
                sizeLabel,
                descriptions,
                size,
                LongArray(slots.size) { if (outputs.ready(it)) metrics.previewFrames(it) else 0L },
                metrics.compositeFrames,
                metrics.compositeFpsMilli,
            )
            val driveWriter = requested && !inputs.deferDrain(metrics.active)
            if (driveWriter) recorder.poll(config.recording, slots, metrics, now)
            recording.reportDestination(recorder.destinationState())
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
            return controlDeadline(
                now, lastPollUptime, slots.minOf { it.nextDeadlineMs() }, outputs.deadlineMs,
                if (driveWriter) recorder.nextDeadlineMs(now) else Long.MAX_VALUE,
            )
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
        const val INIT_RETRY_MS = 3_000L
    }
}
