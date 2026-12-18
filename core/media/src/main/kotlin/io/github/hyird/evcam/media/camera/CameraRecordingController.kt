package io.github.hyird.evcam.media.camera

import android.content.Context
import android.os.SystemClock
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.media.camera.RecordingEvent as Event
import io.github.hyird.evcam.media.camera.RecordingOperation as Op
import io.github.hyird.evcam.media.jni.NativeCompositor
import io.github.hyird.evcam.media.jni.NativeMetricsSnapshot
import io.github.hyird.evcam.media.playback.SegmentListener
import io.github.hyird.evcam.media.recording.EncodingProfiles
import io.github.hyird.evcam.media.recording.RecordingStage
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.RecordingConfig
import io.github.hyird.evcam.platform.storage.StoragePathHelper
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async

/** Mailbox adapter: snapshot inputs, execute operations, return their identity-bound replies. */
internal class CameraRecordingController(
    private val context: Context,
    private val native: NativeCompositor,
    private val control: CoroutineScope,
    private val resources: MediaResources,
    storage: SettingsSnapshot.Storage,
    private val wake: () -> Unit,
) {
    private class Pending(val work: Op.Work, val result: Deferred<Event>)
    private class Writer(val listener: SegmentListener, val diagnostics: RecordingDiagnostics)

    private val machine = RecordingStateMachine(storage, resources.history, resources.recordingSafety)
    private val lifetime = resources.recording.lifetime
    private var pending: Pending? = null
    private var writer: Writer? = null
    private var released: Deferred<Unit>? = null

    val phase get() = machine.phase(lifetime.retiring)
    val notice get() = machine.notice(phase)
    val progress get() = machine.progress
    val profile get() = machine.session?.profile
    val segment get() = machine.session?.segment ?: 0
    val bitrate get() = machine.session?.bitrate ?: 0
    val location get() = machine.session?.destinations?.active?.location
    val fallingBack get() = machine.preferred == StorageLocation.USB && location == StorageLocation.INTERNAL

    fun destinationState(): RecordingDestinationState? {
        val targets = machine.session?.destinations ?: return null
        return RecordingDestinationState(
            when (machine.preferred) {
                StorageLocation.INTERNAL -> RecordingStorage.INTERNAL
                StorageLocation.USB -> RecordingStorage.USB
                StorageLocation.PUBLIC_DCIM -> RecordingStorage.PUBLIC_DCIM
            },
            targets.pending?.directory?.absolutePath,
            targets.active?.directory?.absolutePath,
            fallingBack,
        )
    }

    fun nextDeadlineMs(now: Long): Long = machine.nextDeadlineMs(now, lifetime.available)
    fun settingsChanged() = dispatch(Event.SettingsChanged)
    fun applyStorage(storage: SettingsSnapshot.Storage) = dispatch(Event.Storage(storage))
    fun stop() = dispatch(Event.Stop)

    fun storageChanged(ejectedRoot: String?) {
        if (ejectedRoot == null) dispatch(Event.Mounted)
        else dispatch(Event.Ejected(ejectedRoot, writer?.let { native.metrics().destinations(it) }))
    }

    private fun NativeMetricsSnapshot.destinations(owner: Writer) =
        Event.Destinations(owner.listener.sessionId, destinationId, attemptId)

    suspend fun poll(config: RecordingConfig, slots: List<CameraSlot>, metrics: NativeMetricsSnapshot, now: Long) {
        val owner = writer
        val event = when {
            slots.none { it.live } -> Event.NoCamera
            owner == null -> Event.Request(
                config.size.width, config.size.height, config.codec, slots.maxOf { it.rateHint },
                config.segmentDurationMs, lifetime.available,
            )
            else -> Event.Sample(metrics.destinations(owner), metrics.active, metrics.fault, metrics.recording(), config.segmentDurationMs)
        }
        if (event is Event.Sample && !event.active) AppLog.w(TAG, "Native writer interrupted: ${native.recordingError()}")
        // A camera loss, fault or segment transition takes precedence over an IO reply
        // that finished concurrently. Never await unfinished work in the mailbox.
        dispatch(event, now)
        val ready = pending
        if (ready != null && ready.result.isCompleted) {
            pending = null
            dispatch(ready.result.await(), now)
        }
        if (event is Event.Sample && owner != null && owner === writer) {
            owner.diagnostics.report(event.stats, slots, requireNotNull(machine.session).destinations.current, now)
        }
    }

    private fun dispatch(event: Event, now: Long = SystemClock.elapsedRealtime()) {
        val previousNotice = notice
        val activeId = machine.session?.destinations?.activeId
        val operations = machine.reduce(event, now)
        val confirmed = machine.session?.destinations
        if (confirmed != null && confirmed.activeId >= 0 && confirmed.activeId != activeId) {
            AppLog.i(TAG, "First sample on destination=${confirmed.activeId} ${confirmed.current.directory}")
        }
        val reason = notice
        if (reason != null && reason != previousNotice && reason != RecordingNotice.WaitingForFrame) {
            AppLog.w(TAG, "Recording recovery: $reason")
        }
        for (operation in operations) when (operation) {
            is Op.Work -> launch(operation)
            is Op.Cancel -> if (pending?.work === operation.work) {
                pending?.result?.cancel()
                pending = null
            }
            is Op.Start -> start(operation)
            is Op.Retire -> retire(operation)
            is Op.ConfigureNext -> {
                check(writer?.listener?.sessionId == operation.sessionId)
                native.configureNext(operation.target.directory, operation.durationMs, operation.reserve, operation.destinationId)
            }
            is Op.Bitrate -> {
                check(writer?.listener?.sessionId == operation.sessionId)
                AppLog.i(TAG, "Bitrate $bitrate -> ${operation.value} lag=${progress?.averageLagMs}ms drops=${progress?.droppedPercent}%")
                native.requestBitrate(operation.value)
            }
            Op.ClearStorageCache -> StoragePathHelper.clearCache()
            Op.RecoverPublications -> resources.playback.recover()
        }
    }

    private fun launch(work: Op.Work) {
        val protectedFile = writer?.listener?.latest ?: resources.recordingSafety.latest
        val result = control.async(Dispatchers.IO) {
            when (work) {
                is Op.Discover -> {
                    val started = SystemClock.elapsedRealtime()
                    val request = work.request
                    val profiles = EncodingProfiles(request.width, request.height, request.fps, request.codec).discover()
                    AppLog.perf(
                        TAG, "discoverEncoders", SystemClock.elapsedRealtime() - started,
                        "size=${request.width}x${request.height} codec=${request.codec} found=${profiles.size}",
                    )
                    Event.Discovered(work, profiles)
                }
                is Op.Probe -> {
                    val prepared = try {
                        StoragePreparation.prepare(context, work, protectedFile)
                    } catch (denied: SecurityException) {
                        AppLog.w(TAG, "Storage permission denied for ${work.location}", denied)
                        null
                    }
                    Event.Prepared(work, prepared)
                }
            }
        }
        pending = Pending(work, result)
        result.invokeOnCompletion { if (it == null) wake() }
    }

    private fun start(operation: Op.Start) {
        if (!lifetime.begin()) {
            dispatch(Event.StartBlocked(operation))
            return
        }
        val listener: SegmentListener
        val probe = operation.probe
        val profile = probe.profile
        var started = false
        val fault = try {
            listener = SegmentListener(resources)
            native.startRecording(
                operation.target.directory, profile, probe.durationMs, System.currentTimeMillis(), probe.reserve, listener,
            ).also { started = it == RecordingStage.NONE }
        } finally {
            if (!started) lifetime.end()
        }
        val now = SystemClock.elapsedRealtime()
        if (started) {
            writer = Writer(listener, RecordingDiagnostics(now, profile))
            AppLog.i(TAG, "Started ${listener.sessionId} ${profile.codecName} dual=${profile.dual} ${profile.width}×${profile.height} target=${operation.target.location}")
        } else AppLog.e(TAG, "Start failed $fault: ${profile.codecName} ${profile.width}×${profile.height}")
        dispatch(Event.Started(operation, listener.sessionId, fault), now)
    }

    private fun retire(operation: Op.Retire) {
        val listener = requireNotNull(writer).listener
        check(listener.sessionId == operation.sessionId)
        writer = null
        resources.recording.reportDestination(null)
        AppLog.i(TAG, "Retiring ${listener.sessionId} fault=${operation.fault} dualOverload=${operation.overloaded}")
        released = lifetime.retire(control, native::stopRecording) { fault ->
            // The EGL owner may already be closed. The listener is pinned to THIS writer,
            // and protects its last publication until a replacement publishes a new one.
            val failed = buildList<Long> {
                while (true) add(listener.failedDestination() ?: break)
            }
            if (fault != RecordingStage.NONE || failed.isNotEmpty()) {
                AppLog.e(TAG, "Recording drain failed session=${listener.sessionId} stage=$fault destinations=$failed")
            }
            dispatch(Event.Finished(listener.sessionId, fault, failed, listener.latest))
            wake()
        }
    }

    suspend fun awaitInputsReleased(onSlow: () -> Unit) { released?.awaitEncoderRelease(onSlow) }

    private companion object { const val TAG = "CameraRecording" }
}
