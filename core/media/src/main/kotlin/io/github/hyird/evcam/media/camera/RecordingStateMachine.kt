package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.domain.camera.RecordingPhase
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.media.camera.RecordingEvent as Event
import io.github.hyird.evcam.media.camera.RecordingOperation as Op
import io.github.hyird.evcam.media.camera.RecordingState as State
import io.github.hyird.evcam.media.recording.EncoderHistory
import io.github.hyird.evcam.media.recording.EncoderSelector
import io.github.hyird.evcam.media.recording.EncodingProfile
import io.github.hyird.evcam.media.recording.RecordingMetrics
import io.github.hyird.evcam.media.recording.RecordingProgress
import io.github.hyird.evcam.media.recording.RecordingStage
import io.github.hyird.evcam.platform.settings.StorageCleanupSettings
import io.github.hyird.evcam.platform.storage.StoragePathHelper
import io.github.hyird.evcam.platform.storage.StoragePathHelper.RecordingTarget
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation

/**
 * Single mailbox reducer. All time is supplied by the event source. Only this reducer feeds
 * the progress windows, encoder selector and route policy; none of them perform device I/O.
 * State is committed before any operation runs, including synchronous start/stop replies.
 */
internal class RecordingStateMachine(
    private var storage: SettingsSnapshot.Storage,
    history: EncoderHistory,
    private val safety: RecordingSafety,
) {
    private val encoders = EncoderSelector(history)
    private val route = RecordingRoute(StoragePathHelper.preferredLocation(storage), safety)
    private var reserve = StorageCleanupSettings.reservedSpaceBytes(storage)
    private var state: State = State.Idle
    private var operations: ArrayList<Op>? = null
    val session get() = state as? RecordingSession
    val preferred get() = route.preferred
    var progress: RecordingProgress? = null
        private set

    fun phase(retiring: RecordingPhase?): RecordingPhase = retiring ?: when (val s = state) {
        State.Idle -> RecordingPhase.IDLE
        is State.Preparing -> RecordingPhase.PREPARING
        is State.Starting -> if (s.cancelled == null) RecordingPhase.PREPARING else RecordingPhase.STOPPING
        is State.Waiting -> if (s.retryAt == null) RecordingPhase.RECOVERING else RecordingPhase.FAILED
        is RecordingSession -> requireNotNull(progress).phase
        is State.Retiring -> RecordingPhase.STOPPING
    }

    fun notice(phase: RecordingPhase): RecordingNotice? = when (phase) {
        RecordingPhase.FAILED, RecordingPhase.RECOVERING -> (state as? State.Waiting)?.reason ?: RecordingNotice.WriteStalled
        RecordingPhase.STARTING -> RecordingNotice.WaitingForFrame
        else -> null
    }

    fun nextDeadlineMs(now: Long, available: Boolean): Long = when (val s = state) {
        is State.Waiting -> if (available && s.reason != RecordingNotice.WaitingForCamera) s.retryAt ?: now else Long.MAX_VALUE
        is RecordingSession -> {
            val sample = requireNotNull(progress).nextDeadlineMs
            if (s.probe == null) minOf(sample, s.nextProbeAt, s.reserveAt) else sample
        }
        // The owner, camera and background jobs each notify the mailbox when ready.
        else -> Long.MAX_VALUE
    }

    fun reduce(event: Event, now: Long): List<Op> {
        when (event) {
            is Event.Request -> request(event, now)
            Event.NoCamera -> interrupt(State.Waiting(RecordingNotice.WaitingForCamera))
            Event.Stop -> {
                encoders.reset()
                interrupt(State.Idle)
            }
            Event.SettingsChanged -> invalidate()
            is Event.Storage -> applyStorage(event.settings)
            Event.Mounted -> {
                route.refresh(preferred)
                invalidate(refreshUsb = preferred == StorageLocation.USB)
            }
            is Event.Ejected -> eject(event, now)
            is Event.Discovered -> discovered(event, now)
            is Event.Prepared -> prepared(event, now)
            is Event.StartBlocked -> {
                val starting = state as? State.Starting
                if (starting != null && starting.start === event.start) state = starting.cancelled ?: State.Idle
            }
            is Event.Started -> started(event, now)
            is Event.Sample -> sample(event, now)
            is Event.Finished -> finished(event, now)
        }
        val result = operations ?: return emptyList()
        operations = null
        return result
    }

    private fun emit(operation: Op) {
        val list = operations ?: ArrayList<Op>(2).also { operations = it }
        list.add(operation)
    }

    private fun request(event: Event.Request, now: Long) {
        if (!event.available) {
            if (state is State.Preparing) interrupt(State.Idle)
            return
        }
        val resting = state as? State.Resting ?: return
        if (resting is State.Waiting && now < (resting.retryAt ?: 0L)) return
        val profile = encoders.selected
        val work = if (profile == null) Op.Discover(event) else probe(profile, event.durationMs, now)
        state = State.Preparing(work)
        emit(work)
    }

    private fun discovered(event: Event.Discovered, now: Long) {
        if ((state as? State.Preparing)?.work !== event.work) return
        val request = event.work.request
        encoders.discovered(event.profiles)
        val profile = encoders.selected
        if (profile == null) {
            state = State.Waiting(RecordingNotice.UnsupportedEncoder(request.width, request.height), now + RETRY_MS)
            return
        }
        val work = probe(profile, request.durationMs, now)
        state = State.Preparing(work)
        emit(work)
    }

    private fun probe(
        profile: EncodingProfile, durationMs: Long, now: Long,
        writer: RecordingSession? = null, stats: RecordingMetrics? = null,
    ) = Op.Probe(
        writer?.id, profile, durationMs, storage, reserve, route.target(now), safety.excludedDirectories(now),
        writer?.destinations?.current, writer?.destinations?.queued, stats, writer?.destinations?.currentId,
        writer?.refreshUsb == true,
    )

    private fun prepared(event: Event.Prepared, now: Long) {
        val work = event.work
        val writer = session
        if (writer == null) {
            if ((state as? State.Preparing)?.work !== work) return
        } else if (writer.id != work.sessionId || writer.probe !== work) return

        val result = event.result
        if (result?.publication == true && safety.publicationVerified(result.target)) emit(Op.RecoverPublications)
        if (writer == null) {
            if (result == null || !result.ready) {
                state = storageFailure(result?.target?.location ?: work.location, now, result?.takeIf { it.publication == false }?.target)
            } else {
                val start = Op.Start(work, result.target)
                state = State.Starting(start)
                emit(start)
            }
            return
        }

        val current = writer.destinations.current
        if (result?.writable == false || (result == null && work.location == current.location)) {
            state = writer.copy(probe = null)
            interrupt(storageFailure(current.location, now))
            return
        }
        // A failed alternative never truncates the current segment or becomes a queued switch.
        val ready = result?.ready == true
        val target = if (result?.ready == true) result.target else current
        if (!ready && (result?.target?.location ?: work.location) == StorageLocation.USB &&
            (work.refreshUsb || result?.target != current)) {
            if (result?.publication == false) route.publicationFailed(result.target, now) else route.usbFailed(now)
        }
        val next = if (!ready) now + PROBE_MS else nextProbe(now, current, target)
        val fresh = work.refreshUsb && ready && target.location == StorageLocation.USB
        val updated = writer.copy(probe = null, nextProbeAt = next, refreshUsb = work.refreshUsb && !fresh)
        state = configure(updated, target, writer.durationMs, fresh)
    }

    private fun started(event: Event.Started, now: Long) {
        val starting = state as? State.Starting ?: return
        if (starting.start !== event.start) return
        val start = event.start
        val fault = event.fault
        if (fault != RecordingStage.NONE) {
            state = starting.cancelled ?: when {
                fault.storage -> storageFailure(start.target.location, now, start.target.takeIf { fault == RecordingStage.PUBLISH })
                fault == RecordingStage.CAPTURE -> State.Waiting(RecordingNotice.WriteStalled, now + RETRY_MS)
                else -> encoderFailure(EncoderFailureCause.START_FAILED, fault, now)
            }
            return
        }
        val destinations = SegmentDestinations(start.target)
        if (starting.cancelled != null) {
            // Cancellation can invalidate the request, but not abandon a successfully acquired writer.
            state = State.Retiring(event.sessionId, destinations, starting.cancelled)
            emit(Op.Retire(event.sessionId, RecordingStage.NONE, false))
            return
        }
        val probe = start.probe
        progress = RecordingProgress(now, probe.profile.bitrates)
        state = RecordingSession(
            event.sessionId, probe.profile, destinations, probe.durationMs, probe.reserve,
            nextProbe(now, start.target, start.target),
        )
    }

    private fun sample(event: Event.Sample, now: Long) {
        val writer = session ?: return
        val observed = event.observed
        if (observed.sessionId != writer.id) return
        val targets = writer.destinations.observe(observed.writtenId, observed.attemptId)
        val stats = event.stats
        val tracker = requireNotNull(progress)
        val fault = if (event.active) tracker.update(now, stats) else event.fault
        val overloaded = event.active && fault == RecordingStage.NONE && writer.profile.dual && tracker.overloaded
        if (!event.active || fault != RecordingStage.NONE || overloaded) {
            val retry = when {
                // Only the publication callbacks identify failed destinations. A watchdog
                // timeout at PUBLISH may in fact be followed by a successful publication.
                fault == RecordingStage.PREVIOUS_DESTINATION || fault == RecordingStage.PUBLISH -> State.Waiting(RecordingNotice.SaveFailed)
                fault.storage -> storageFailure(targets.attempt.location, now)
                fault == RecordingStage.CAPTURE || fault == RecordingStage.PRESENT -> State.Waiting(RecordingNotice.WriteStalled)
                else -> encoderFailure(
                    if (!event.active || overloaded) EncoderFailureCause.INTERRUPTED else EncoderFailureCause.STALLED,
                    fault, now, overloaded,
                )
            }
            interrupt(retry, fault, overloaded)
            return
        }

        var pending = writer.probe
        var prepared = writer.preparedSegment
        var next = writer.nextProbeAt
        val plannedSegment = pending?.stats?.segmentIndex
        if (pending != null && (pending.currentId != targets.currentId ||
                (plannedSegment != null && plannedSegment != stats.segmentIndex))) {
            emit(Op.Cancel(pending))
            pending = null
            prepared = -1
            next = 0L
        }
        var reserveAt = if (reserve > 0 && prepared != stats.segmentIndex && stats.remainingMs >= 0) {
            now + (stats.remainingMs - PROBE_MS).coerceAtLeast(0L)
        } else Long.MAX_VALUE
        val updated = configure(writer, targets.queued, event.durationMs)
        val segment = if (stats.writtenSamples == 0L) 0 else stats.segmentIndex + 1
        val requested = tracker.targetBitrate
        if (requested != writer.requestedBitrate && requested != stats.bitrate) emit(Op.Bitrate(writer.id, requested))
        var current = if (targets === writer.destinations && segment == writer.segment && stats.bitrate == writer.bitrate &&
            requested == writer.requestedBitrate && reserveAt == writer.reserveAt && pending === writer.probe) updated else updated.copy(
            destinations = targets, segment = segment, bitrate = stats.bitrate, requestedBitrate = requested,
            probe = pending, nextProbeAt = next, preparedSegment = prepared, reserveAt = reserveAt,
        )
        if (pending == null && (now >= next || now >= reserveAt)) {
            val plan = if (now >= reserveAt) stats else null
            if (plan != null) {
                prepared = stats.segmentIndex
                reserveAt = Long.MAX_VALUE
            }
            val work = probe(current.profile, event.durationMs, now, current, plan)
            current = current.copy(probe = work, preparedSegment = prepared, reserveAt = reserveAt)
            emit(work)
        }
        state = current
    }

    private fun configure(
        writer: RecordingSession, target: RecordingTarget, duration: Long, freshMount: Boolean = false,
    ): RecordingSession {
        val destinations = writer.destinations.queue(target, freshMount)
        if (destinations === writer.destinations && duration == writer.durationMs && reserve == writer.reserve) return writer
        emit(Op.ConfigureNext(writer.id, destinations.queuedId, target, duration, reserve))
        return writer.copy(destinations = destinations, durationMs = duration, reserve = reserve)
    }

    private fun nextProbe(now: Long, current: RecordingTarget, queued: RecordingTarget): Long =
        if (preferred == StorageLocation.USB || current.location == StorageLocation.USB || queued.location == StorageLocation.USB)
            now + PROBE_MS else Long.MAX_VALUE

    private fun applyStorage(settings: SettingsSnapshot.Storage) {
        if (storage == settings) return
        val routeChanged = storage.location != settings.location || storage.customUsbPath != settings.customUsbPath ||
            storage.detectedUsbPath != settings.detectedUsbPath
        storage = settings
        reserve = StorageCleanupSettings.reservedSpaceBytes(settings)
        route.refresh(StoragePathHelper.preferredLocation(settings))
        invalidate(refreshUsb = routeChanged && preferred == StorageLocation.USB)
        val writer = session ?: return
        if (routeChanged && writer.destinations.queuedId != writer.destinations.currentId) {
            state = configure(writer, writer.destinations.current, writer.durationMs)
        }
    }

    private fun eject(event: Event.Ejected, now: Long) {
        val writer = session
        val probingUsb = writer?.probe?.location == StorageLocation.USB
        val opening = state is State.Preparing || state is State.Starting
        invalidate()
        if (writer == null) {
            // Before the resolver returns there is no trustworthy path to compare with the root.
            if (opening && preferred == StorageLocation.USB) route.usbFailed(now)
            return
        }
        val observed = event.observed
        val targets = if (observed?.sessionId == writer.id) {
            writer.destinations.observe(observed.writtenId, observed.attemptId)
        } else writer.destinations
        if (route.eject(event.root, targets.current, targets.queued, now) || route.affected(event.root, targets.attempt)) {
            route.usbFailed(now)
            interrupt(State.Waiting(RecordingNotice.UsbRemoved))
        } else {
            if (probingUsb && targets.current.location != StorageLocation.USB) route.usbFailed(now)
            val updated = requireNotNull(session).copy(destinations = targets)
            state = if (route.affected(event.root, targets.queued)) configure(updated, targets.current, writer.durationMs) else updated
        }
    }

    private fun invalidate(refreshUsb: Boolean = false) {
        val writer = session
        if (writer == null) interrupt(State.Idle) else {
            writer.probe?.let { emit(Op.Cancel(it)) }
            state = writer.copy(
                probe = null, preparedSegment = -1, nextProbeAt = 0L, reserveAt = Long.MAX_VALUE,
                refreshUsb = refreshUsb || writer.refreshUsb,
            )
        }
    }

    private fun storageFailure(location: StorageLocation, now: Long, publication: RecordingTarget? = null): State.Waiting {
        if (location != StorageLocation.USB) return State.Waiting(RecordingNotice.StorageUnavailable, now + RETRY_MS)
        emit(Op.ClearStorageCache)
        if (publication != null) route.publicationFailed(publication, now) else route.usbFailed(now)
        return State.Waiting(RecordingNotice.UsbUnwritable)
    }

    private fun encoderFailure(
        cause: EncoderFailureCause, fault: RecordingStage, now: Long, overloaded: Boolean = false,
    ): State.Waiting {
        val failure = encoders.failure(cause, fault, overloaded)
            ?: return State.Waiting(RecordingNotice.WriteStalled, now + RETRY_MS)
        return State.Waiting(failure, if (failure.recovery == EncoderRecovery.EXHAUSTED) now + RETRY_MS else null)
    }

    private fun interrupt(next: State.Resting, fault: RecordingStage = RecordingStage.NONE, overloaded: Boolean = false) {
        when (val s = state) {
            is State.Resting -> state = next
            is State.Preparing -> {
                state = next
                emit(Op.Cancel(s.work))
            }
            is State.Starting -> state = State.Starting(s.start, next)
            is State.Retiring -> state = State.Retiring(s.sessionId, s.destinations, next)
            is RecordingSession -> {
                progress = null
                state = State.Retiring(s.id, s.destinations, next)
                s.probe?.let { emit(Op.Cancel(it)) }
                emit(Op.Retire(s.id, fault, overloaded))
            }
        }
    }

    private fun finished(event: Event.Finished, now: Long) {
        val retiring = state as? State.Retiring ?: return
        if (retiring.sessionId != event.sessionId) return
        if (event.latest != null) safety.latest = event.latest
        var next = retiring.next
        val retryPublication = event.fault == RecordingStage.PUBLISH &&
            (next as? State.Waiting)?.reason == RecordingNotice.SaveFailed
        var usbFailed = false
        for (id in event.failedDestinations) {
            val target = retiring.destinations[id]
            // Failures can concern multiple old segments, including repeated writes to the
            // same directory. Never infer an ID from the last observed target transition.
            if (target.location == StorageLocation.USB) {
                route.publicationFailed(target, now, blockUsb = false)
                usbFailed = true
                if (retryPublication) next = State.Waiting(RecordingNotice.UsbUnwritable)
            } else if (retryPublication) next = State.Waiting(RecordingNotice.StorageUnavailable, now + RETRY_MS)
        }
        if (usbFailed) emit(Op.ClearStorageCache)
        state = next
    }

    private companion object {
        const val RETRY_MS = 5_000L
        const val PROBE_MS = 5_000L
    }
}
