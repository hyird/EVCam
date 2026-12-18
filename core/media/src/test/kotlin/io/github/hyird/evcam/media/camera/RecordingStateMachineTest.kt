package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.domain.camera.RecordingIntentPolicy
import io.github.hyird.evcam.domain.camera.RecordingPhase
import io.github.hyird.evcam.domain.settings.RecordingCodec
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.media.camera.RecordingEvent as Event
import io.github.hyird.evcam.media.camera.RecordingOperation as Op
import io.github.hyird.evcam.media.recording.EncoderHistory
import io.github.hyird.evcam.media.recording.EncodingProfile
import io.github.hyird.evcam.media.recording.RecordingMetrics
import io.github.hyird.evcam.media.recording.RecordingStage
import io.github.hyird.evcam.platform.storage.StoragePathHelper.RecordingTarget
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class RecordingStateMachineTest {
    private val internal = RecordingTarget(INTERNAL, File("/data/recordings"))
    private val usb = RecordingTarget(USB, File("/storage/A/recordings"))
    private val other = RecordingTarget(USB, File("/storage/B/recordings"))
    private val disk = SettingsSnapshot.Storage(location = INTERNAL.name)
    private val removable = SettingsSnapshot.Storage(location = USB.name)
    private val avc = EncodingProfile("avc", false, true, false, 1920, 1080, 30, 2_000_000..6_000_000)
    private val hevc = avc.copy(codecName = "hevc", hevc = true)
    private val none = RecordingStage.NONE

    private inline fun <reified T : Op> List<Op>.one() = filterIsInstance<T>().single()
    private fun request(available: Boolean = true, duration: Long = 60_000) =
        Event.Request(1920, 1080, RecordingCodec.AUTO, 30, duration, available)

    private fun ready(probe: Op.Probe, target: RecordingTarget) =
        Event.Prepared(probe, StoragePreparation(target, true, true, true.takeIf { target.location == USB }))

    private fun sample(
        id: Long, frame: Long = 1, written: Long = 0, attempted: Long = written,
        segment: Int = 0, remaining: Long = -1, fault: RecordingStage = RecordingStage.NONE,
        duration: Long = 60_000, mux: RecordingStage = RecordingStage.CODEC,
    ) = Event.Sample(
        Event.Destinations(id, written, attempted), fault == none, fault,
        RecordingMetrics(frame, frame, frame, 0, segment, frame * 1_000, avc.bitrate, muxStage = mux, remainingMs = remaining),
        duration,
    )

    private inner class Timeline(
        settings: SettingsSnapshot.Storage = disk, val safety: RecordingSafety = RecordingSafety(),
        val history: EncoderHistory = EncoderHistory(),
    ) {
        val machine = RecordingStateMachine(settings, history, safety)
        var now = 0L
        val phase get() = machine.phase(null)
        val notice get() = machine.notice(phase)
        val deadline get() = machine.nextDeadlineMs(now, available = true)
        val session get() = requireNotNull(machine.session)
        fun send(event: Event) = machine.reduce(event, now)
        fun probe(vararg profiles: EncodingProfile): Op.Probe {
            val first = send(request()).single()
            if (first is Op.Probe) return first
            val queue = if (profiles.isEmpty()) ArrayDeque(listOf(avc)) else ArrayDeque(profiles.asList())
            return send(Event.Discovered(first as Op.Discover, queue)).one()
        }
        fun start(id: Long, target: RecordingTarget = internal, probe: Op.Probe = this.probe()): Op.Start {
            val start = send(ready(probe, target)).one<Op.Start>()
            send(Event.Started(start, id, none))
            return start
        }
        fun finish(id: Long, fault: RecordingStage = none, vararg failed: Long) =
            send(Event.Finished(id, fault, failed.asList(), null))
    }

    @Test fun stopDuringDiscoveryPreflightAndAcquiredStartCannotResurrectTheRequest() {
        val t = Timeline()
        val discover = t.send(request()).one<Op.Discover>()
        assertSame(discover, t.send(Event.Stop).one<Op.Cancel>().work)
        val live = t.send(request()).one<Op.Discover>()
        assertTrue(t.send(Event.Discovered(discover, ArrayDeque(listOf(hevc)))).isEmpty())
        val stale = t.send(Event.Discovered(live, ArrayDeque(listOf(avc)))).one<Op.Probe>()
        assertSame(stale, t.send(Event.Stop).one<Op.Cancel>().work)
        val probe = t.probe()
        assertTrue(t.send(ready(stale, usb)).isEmpty())
        val start = t.send(ready(probe, internal)).one<Op.Start>()
        t.send(Event.Stop)
        assertTrue(t.send(request()).isEmpty())
        assertEquals(41L, t.send(Event.Started(start, 41, none)).one<Op.Retire>().sessionId)
        assertNull(t.machine.session)
        assertTrue(t.send(Event.Stop).isEmpty())
        assertTrue(t.send(Event.Started(start, 41, none)).isEmpty())
        t.finish(40, RecordingStage.PUBLISH, 0)
        assertEquals(RecordingPhase.STOPPING, t.phase)
        t.finish(41)
        assertEquals(RecordingPhase.IDLE, t.phase)
        assertEquals(Long.MAX_VALUE, t.deadline)
        t.start(42)
        assertTrue(t.send(Event.Started(start, 41, RecordingStage.CODEC)).isEmpty())
        assertTrue(t.send(sample(41, written = 99, fault = RecordingStage.WRITE)).isEmpty())
        assertEquals(42L, t.session.id)
        assertEquals(RecordingPhase.STARTING, t.phase)
    }

    @Test fun ejectionInvalidatesPreflightAndWithdrawsOnlySwitchesThatWereNotAttempted() {
        val t = Timeline(removable)
        val lost = t.probe()
        val eject = Event.Ejected("/storage/A")
        assertSame(lost, t.send(eject).one<Op.Cancel>().work)
        val fallback = t.probe()
        assertEquals(INTERNAL, fallback.location)
        assertTrue(t.send(ready(lost, usb)).isEmpty())
        t.start(1, internal, fallback)
        t.send(Event.Mounted)
        val retry = t.send(sample(1)).one<Op.Probe>()
        assertSame(retry, t.send(eject).one<Op.Cancel>().work)
        assertTrue(t.send(ready(retry, usb)).isEmpty())
        t.send(Event.Mounted)
        val mounted = t.send(sample(1, 2)).one<Op.Probe>()
        val switch = t.send(ready(mounted, usb)).one<Op.ConfigureNext>()
        assertEquals(usb, t.session.destinations.pending)
        assertEquals(internal, t.session.destinations.active)
        val withdraw = t.send(Event.Ejected("/storage/A", Event.Destinations(1, 0, 0))).one<Op.ConfigureNext>()
        assertEquals(internal, withdraw.target)
        assertNotEquals(0L, withdraw.destinationId)
        assertNotEquals(switch.destinationId, withdraw.destinationId)
        val attempted = Event.Destinations(1, 0, switch.destinationId)
        assertEquals(1L, t.send(Event.Ejected("/storage/A", attempted)).one<Op.Retire>().sessionId)
        t.finish(1)
        assertEquals(RecordingNotice.UsbRemoved, t.notice)
        assertEquals(INTERNAL, t.probe().location)
    }

    @Test fun failedStartChoosesTheNextCodecOnceAndIgnoresADuplicateFailure() {
        val t = Timeline()
        val first = t.send(ready(t.probe(avc, hevc), internal)).one<Op.Start>()
        val failed = Event.Started(first, 1, RecordingStage.CODEC)
        t.send(failed)
        assertEquals(RecordingNotice.EncoderFailure(EncoderFailureCause.START_FAILED, EncoderRecovery.SWITCH), t.notice)
        assertEquals(t.now, t.deadline)
        val second = t.send(ready(t.probe(), internal)).one<Op.Start>()
        assertEquals(hevc, second.probe.profile)
        assertTrue(t.send(failed).isEmpty())
        t.send(Event.Started(second, 2, RecordingStage.CODEC))
        assertEquals(RecordingNotice.EncoderFailure(EncoderFailureCause.START_FAILED, EncoderRecovery.EXHAUSTED), t.notice)
        assertEquals(5_000L, t.deadline)
        t.now = 4_999
        assertTrue(t.send(request()).isEmpty())
        t.now++
        assertEquals(avc, t.probe().profile)
    }

    @Test fun failedAlternativeCannotReplaceAHealthySegmentOrLeakIntoANewRequest() {
        val t = Timeline()
        t.start(1)
        t.send(sample(1))
        t.send(Event.Storage(removable))
        val check = t.send(sample(1, 2)).one<Op.Probe>()
        val rejected = Event.Prepared(check, StoragePreparation(usb, true, false, false))
        assertTrue(t.send(rejected).isEmpty())
        assertEquals(internal, t.session.destinations.active)
        assertNull(t.session.destinations.pending)
        t.send(Event.Stop)
        t.finish(1)
        t.send(Event.Mounted)
        val retry = t.probe()
        assertEquals(setOf(usb.directory), retry.excludedUsb)
        t.start(2, other, retry)
        t.now = RecordingRoute.PUBLICATION_COOLDOWN_MS
        assertTrue(t.send(rejected).isEmpty())
        assertTrue(t.safety.excludedDirectories(t.now).isEmpty())
        assertEquals(other, t.session.destinations.current)
    }

    @Test fun queuedAndAttemptedAreNotWritesEvenWhenAnotherSwitchIsAlreadyQueued() {
        val initial = SegmentDestinations(internal)
        val pending = initial.queue(usb)
        val queued = pending.queue(other).observe(0, pending.queuedId)
        assertEquals(internal, queued.active)
        assertEquals(usb, queued.attempt)
        assertEquals(other, queued.pending)
        val rotated = queued.observe(pending.queuedId, queued.queuedId)
        assertEquals(usb, rotated.active)
        assertEquals(other, rotated.attempt)
        assertEquals(other, rotated.pending)
        assertEquals(internal, rotated[0])
        assertNull(initial.active)
        assertNull(rotated.observe(queued.queuedId, queued.queuedId).pending)
    }

    @Test fun recoveryChangesDurationAndResolutionWithoutAcceptingOldCodecOrStorageReplies() {
        val t = Timeline()
        t.start(10, probe = t.probe(avc, hevc))
        t.send(sample(10, fault = RecordingStage.CODEC)).one<Op.Retire>()
        t.finish(10)
        assertEquals(RecordingNotice.EncoderFailure(EncoderFailureCause.INTERRUPTED, EncoderRecovery.SWITCH), t.notice)
        val old = t.probe()
        assertEquals(hevc, old.profile)
        t.send(Event.SettingsChanged)
        val longer = t.send(request(duration = 300_000)).one<Op.Probe>()
        assertEquals(300_000L, longer.durationMs)
        assertEquals(hevc, longer.profile)
        assertTrue(t.send(ready(old, internal)).isEmpty())
        assertSame(longer, t.send(Event.Stop).one<Op.Cancel>().work)

        // The engine replaces the entire pipeline for a new resolution.
        val replacement = Timeline(disk, t.safety, t.history)
        val config = Event.Request(3840, 2160, RecordingCodec.HEVC, 25, 180_000, true)
        val discover = replacement.send(config).one<Op.Discover>()
        val uhd = hevc.copy(width = 3840, height = 2160, rateHint = 25)
        val current = replacement.send(Event.Discovered(discover, ArrayDeque(listOf(uhd)))).one<Op.Probe>()
        assertTrue(t.send(ready(longer, usb)).isEmpty())
        assertTrue(replacement.send(ready(longer, usb)).isEmpty())
        val started = replacement.start(11, internal, current)
        assertEquals(uhd, started.probe.profile)
        assertEquals(180_000L, replacement.session.durationMs)
        assertTrue(replacement.send(sample(10, fault = RecordingStage.CODEC)).isEmpty())
        assertEquals(uhd, replacement.session.profile)
    }

    @Test fun noBusyDeadlineForCameraOwnerOrWorkAndRetriesRespectVirtualTime() {
        val t = Timeline()
        t.send(Event.NoCamera)
        assertEquals(RecordingNotice.WaitingForCamera, t.notice)
        assertEquals(Long.MAX_VALUE, t.deadline)
        assertTrue(t.send(request(available = false)).isEmpty())
        val discover = t.send(request()).one<Op.Discover>()
        assertEquals(Long.MAX_VALUE, t.deadline)
        t.send(Event.Discovered(discover, ArrayDeque()))
        assertEquals(RecordingNotice.UnsupportedEncoder(1920, 1080), t.notice)
        assertEquals(5_000L, t.deadline)
        t.now = 4_999
        assertTrue(t.send(request()).isEmpty())
        t.now++
        val denied = t.probe()
        t.send(Event.Prepared(denied, null))
        assertEquals(RecordingNotice.StorageUnavailable, t.notice)
        assertEquals(10_000L, t.deadline)
        t.now = 10_000
        assertEquals(Long.MAX_VALUE, t.machine.nextDeadlineMs(t.now, available = false))
        val blocked = t.send(ready(t.probe(), internal)).one<Op.Start>()
        t.send(Event.StartBlocked(blocked))
        assertEquals(Long.MAX_VALUE, t.deadline)
        t.start(1)
        assertEquals(11_000L, t.deadline)
        t.now = 11_300
        t.send(sample(1, frame = 0, written = -1, attempted = 0))
        assertEquals(12_000L, t.deadline)
        t.now = 12_000
        t.send(sample(1, frame = 0, written = -1, attempted = 0))
        assertEquals(RecordingPhase.RECOVERING, t.phase)
        t.now = 14_700
        t.send(sample(1, frame = 0, written = -1, attempted = 0))
        assertEquals(15_000L, t.deadline)
        t.now = 15_000
        val fault = t.send(sample(1, frame = 0, written = -1, attempted = 0)).one<Op.Retire>()
        assertEquals(RecordingStage.CAPTURE, fault.fault)
        assertEquals(Long.MAX_VALUE, t.deadline)
        t.finish(1)
        assertEquals(t.now, t.deadline)
        assertEquals(avc, t.probe().profile)
    }

    @Test fun reservationBelongsToOneSegmentAndOneStorageSnapshot() {
        val t = Timeline()
        t.start(7)
        t.now = 100
        t.send(sample(7, remaining = 5_600))
        assertEquals(700L, t.deadline)
        t.now = 700
        val first = t.send(sample(7, frame = 2, remaining = 5_000)).one<Op.Probe>()
        assertEquals(0, first.stats?.segmentIndex)
        assertEquals(1_000L, t.deadline)
        t.now = 800
        val rotated = t.send(sample(7, frame = 3, segment = 1, remaining = 59_000))
        assertSame(first, rotated.one<Op.Cancel>().work)
        val health = rotated.one<Op.Probe>()
        assertNull(health.stats)
        assertTrue(t.send(Event.Prepared(first, StoragePreparation(internal, false, false, null))).isEmpty())
        val updated = disk.copy(reservedGb = 9)
        assertSame(health, t.send(Event.Storage(updated)).one<Op.Cancel>().work)
        t.send(Event.SettingsChanged)
        val changes = t.send(sample(7, frame = 4, segment = 1, remaining = 4_000, duration = 180_000))
        val next = changes.one<Op.ConfigureNext>()
        assertEquals(0L, next.destinationId)
        assertEquals(180_000L, next.durationMs)
        assertEquals(9L shl 30, next.reserve)
        val reserve = changes.one<Op.Probe>()
        assertEquals(1, reserve.stats?.segmentIndex)
        assertEquals(updated, reserve.storage)
        assertTrue(t.send(ready(health, usb)).isEmpty())
        assertTrue(t.send(ready(reserve, internal)).isEmpty())
        assertTrue(t.send(sample(7, frame = 5, segment = 1, remaining = 3_000, duration = 180_000)).isEmpty())
        assertEquals(7L, t.session.id)
    }

    @Test fun aSamePathRemountHasANewIdAndInvalidatesAnOldHealthCheckOnFirstWrite() {
        val t = Timeline(removable)
        t.start(4, usb)
        t.send(sample(4))
        t.send(Event.Mounted)
        val mounted = t.send(sample(4, frame = 2)).one<Op.Probe>()
        assertTrue(mounted.refreshUsb)
        val switch = t.send(ready(mounted, usb)).one<Op.ConfigureNext>()
        assertNotEquals(0L, switch.destinationId)
        assertEquals(0L, t.session.destinations.activeId)
        t.now = 5_000
        val old = t.send(sample(4, 3, attempted = switch.destinationId)).one<Op.Probe>()
        assertEquals(0L, t.session.destinations.activeId)
        val after = t.send(sample(4, 4, written = switch.destinationId))
        assertSame(old, after.one<Op.Cancel>().work)
        assertTrue(t.send(Event.Prepared(old, StoragePreparation(usb, false, false, null))).isEmpty())
        assertEquals(switch.destinationId, t.session.destinations.activeId)
        assertNull(t.session.destinations.pending)
        assertEquals(RecordingPhase.RECORDING, t.phase)
    }

    @Test fun drainingMultipleFailuresAfterPipelineReplacementIsolatesOnlyTheReportedDrives() {
        val old = Timeline(removable)
        old.start(100, usb)
        old.send(sample(100))
        old.send(Event.Mounted)
        val second = old.send(ready(old.send(sample(100, 2)).one(), other)).one<Op.ConfigureNext>()
        old.send(sample(100, 3, written = second.destinationId))
        old.send(Event.Storage(disk))
        val third = old.send(ready(old.send(sample(100, 4, written = second.destinationId)).one(), internal)).one<Op.ConfigureNext>()
        old.send(sample(100, 5, written = third.destinationId))
        old.send(sample(100, written = third.destinationId, fault = RecordingStage.PREVIOUS_DESTINATION)).one<Op.Retire>()
        val next = Timeline(removable, old.safety, old.history)
        assertTrue(next.send(request(available = false)).isEmpty())
        val lastGood = File(internal.directory, "saved.mp4")
        old.send(Event.Finished(100, RecordingStage.PREVIOUS_DESTINATION, listOf(0, second.destinationId), lastGood))
        assertEquals(RecordingNotice.SaveFailed, old.notice)
        assertEquals(lastGood, next.safety.latest)
        val candidate = next.probe()
        assertEquals(USB, candidate.location)
        assertEquals(setOf(usb.directory, other.directory), candidate.excludedUsb)
        val healthy = RecordingTarget(USB, File("/storage/C/recordings"))
        next.start(101, healthy, candidate)
        val stale = Event.Finished(100, RecordingStage.PUBLISH, listOf(0), File("wrong.mp4"))
        assertTrue(old.send(stale).isEmpty())
        assertTrue(next.send(stale).isEmpty())
        assertEquals(lastGood, next.safety.latest)
        assertEquals(healthy, next.session.destinations.current)
        next.send(Event.Stop)
        next.finish(101)
        assertEquals(lastGood, next.safety.latest)
        next.now = RecordingRoute.PUBLICATION_COOLDOWN_MS
        val verified = next.probe()
        assertTrue(verified.excludedUsb.isEmpty())
        val recovered = next.send(ready(verified, usb))
        assertTrue(Op.RecoverPublications in recovered)
        assertEquals(usb, recovered.one<Op.Start>().target)
        assertTrue(next.send(ready(verified, usb)).isEmpty())
    }

    @Test fun publishWatchdogAloneCannotQuarantineAWorkingDrive() {
        val t = Timeline(removable)
        t.start(1, usb)
        t.send(sample(1))
        t.now = 5_000
        val retire = t.send(sample(1, mux = RecordingStage.PUBLISH)).one<Op.Retire>()
        assertEquals(RecordingStage.PUBLISH, retire.fault)
        t.finish(1)
        val retry = t.probe()
        assertEquals(USB, retry.location)
        assertTrue(retry.excludedUsb.isEmpty())
        assertEquals(avc, retry.profile)
    }

    @Test fun installScreenOffManualStopAndFailedPublicationDoNotRestartAnUnwantedWriter() = runTest {
        val policy = RecordingIntentPolicy(automatic = true)
        policy.setConditions(true, null)
        val lifetime = RecordingLifetime {}
        val encoder = CompletableDeferred<Unit>()
        val file = CompletableDeferred<RecordingStage>()
        val old = Timeline(removable)
        assertTrue(policy.requested)
        val initial = old.send(ready(old.probe(), usb)).one<Op.Start>()
        assertTrue(lifetime.begin())
        old.send(Event.Started(initial, 1, none))
        val install = async(start = CoroutineStart.UNDISPATCHED) { lifetime.pauseForInstall() }
        assertTrue(lifetime.paused.value)
        val retire = old.send(Event.Stop).one<Op.Retire>()
        val release = lifetime.retire(this, { released -> encoder.await(); released(); file.await() }) { result ->
            old.finish(retire.sessionId, result, 0)
        }
        policy.setConditions(false, null)
        policy.toggle()
        assertTrue(old.send(Event.Stop).isEmpty())
        val replacement = Timeline(removable, old.safety, old.history)
        assertEquals(RecordingPhase.STOPPING, replacement.machine.phase(lifetime.retiring))
        encoder.complete(Unit)
        release.await()
        assertEquals(RecordingPhase.FINALIZING, replacement.machine.phase(lifetime.retiring))
        assertFalse(install.isCompleted)
        assertFalse(lifetime.begin())
        policy.setConditions(true, null)
        assertFalse(policy.requested)
        file.complete(RecordingStage.PUBLISH)
        assertNull(install.await())
        assertEquals(RecordingCompletion(1, true), lifetime.completion.value)
        assertEquals(RecordingPhase.IDLE, replacement.phase)
        assertEquals(Long.MAX_VALUE, replacement.deadline)
        assertFalse(policy.requested)
        policy.toggle()
        assertTrue(policy.requested && lifetime.available)
        val probe = replacement.probe()
        assertEquals(setOf(usb.directory), probe.excludedUsb)
        val restart = replacement.send(ready(probe, internal)).one<Op.Start>()
        assertTrue(lifetime.begin())
        replacement.send(Event.Started(restart, 2, none))
        replacement.send(Event.Stop)
        lifetime.retire(this, { released -> released(); none }) { replacement.finish(2, it) }.await()
        testScheduler.runCurrent()
        assertEquals(RecordingCompletion(2, false), lifetime.completion.value)
    }

    @Test fun cancellingInstallerReturnsOnlyItsOwnReservation() = runTest {
        val lifetime = RecordingLifetime {}
        assertTrue(lifetime.begin())
        val install = async(start = CoroutineStart.UNDISPATCHED) { lifetime.pauseForInstall() }
        assertNull(lifetime.pauseForInstall())
        install.cancelAndJoin()
        assertFalse(lifetime.paused.value)
        assertFalse(lifetime.available)
        lifetime.end()
        val first = requireNotNull(lifetime.pauseForInstall())
        assertFalse(lifetime.begin())
        first.close()
        val second = requireNotNull(lifetime.pauseForInstall())
        first.close()
        assertFalse(lifetime.begin())
        second.close()
        assertTrue(lifetime.begin())
        lifetime.end()
    }

    @Test fun all4096FourFaultSchedulesRejectRetiredRepliesAndPreserveAcceptedWrites() {
        // Exhaustive base-8 sequences, not random scheduling. Each turn crosses a genuine
        // writer boundary, allowing replies from the preceding turn to arrive out of order.
        repeat(1 shl 12) { trace ->
            val t = Timeline(removable)
            var id = 1L
            var probe = t.probe()
            var start = t.start(id, usb, probe)
            repeat(4) { turn ->
                t.now += 1_000
                val frame = sample(id, frame = 30, remaining = 3_000)
                val reserve = t.send(frame).one<Op.Probe>()
                assertEquals(RecordingPhase.RECORDING, t.phase)
                val fault = (trace shr (turn * 3)) and 7
                val operations = when (fault) {
                    0 -> t.send(Event.Stop)
                    1 -> t.send(Event.NoCamera)
                    2 -> t.send(sample(id, fault = RecordingStage.CODEC))
                    3 -> t.send(sample(id, fault = RecordingStage.WRITE))
                    4 -> t.send(sample(id, fault = RecordingStage.PREVIOUS_DESTINATION))
                    5 -> t.send(sample(id, fault = RecordingStage.PRESENT))
                    6 -> t.send(Event.Prepared(reserve, StoragePreparation(t.session.destinations.current, false, false, null)))
                    else -> {
                        t.now += 5_000
                        t.send(sample(id, frame = 30, mux = RecordingStage.SYNC))
                    }
                }
                assertEquals(id, operations.one<Op.Retire>().sessionId)
                assertTrue(t.send(request()).isEmpty())
                assertNull(t.machine.session)
                assertTrue(t.send(ready(reserve, other)).isEmpty())
                t.finish(id)
                val old = id++
                t.now += 5_000
                val replacement = t.probe()
                assertTrue(t.send(ready(probe, usb)).isEmpty())
                val target = if (replacement.location == USB) usb else internal
                val newStart = t.start(id, target, replacement)
                assertTrue(t.send(Event.Started(start, old, RecordingStage.CODEC)).isEmpty())
                assertTrue(t.send(frame).isEmpty())
                assertTrue(t.finish(old, RecordingStage.PUBLISH, 0).isEmpty())
                assertEquals(RecordingPhase.STARTING, t.phase)
                assertEquals(id, t.session.id)
                assertEquals(target, t.session.destinations.pending)
                assertNull(t.session.destinations.active)
                assertTrue(t.safety.excludedDirectories(t.now).isEmpty())
                start = newStart
                probe = replacement
            }
        }
    }
}
