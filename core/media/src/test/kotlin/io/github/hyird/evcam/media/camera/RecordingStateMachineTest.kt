package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.domain.camera.RecordingPhase
import io.github.hyird.evcam.media.recording.RecordingStage
import io.github.hyird.evcam.platform.storage.StoragePathHelper.RecordingTarget
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class RecordingStateMachineTest {
    @Test fun cancelledProbeCannotCreateWriterAndRetryWaitsForDeadline() {
        val state = RecordingStateMachine<String>()
        state.preparing()
        state.invalidatePreparation()
        assertThrows(IllegalStateException::class.java) { state.started("stale") }
        state.preparing()
        state.retry(RecordingNotice.StorageUnavailable, 2500)
        assertFalse(state.canPrepare(2499))
        assertTrue(state.canPrepare(2500))
        state.preparing()
        state.started("live")
        state.invalidatePreparation()
        assertEquals(RecordingPhase.STARTING, state.phase(RecordingPhase.STARTING, null))
        assertEquals("live", state.detach())
        assertNull(state.detach())
        assertEquals(RecordingPhase.IDLE, state.phase(null, null))
    }

    @Test fun installWaitsForDetachedFileAndObservesFailureEvenWhenSessionWasReplaced() = runTest {
        val lifetime = RecordingLifetime {}
        val encoder = CompletableDeferred<Unit>()
        val file = CompletableDeferred<RecordingStage>()
        assertTrue(lifetime.begin())
        val install = async(start = CoroutineStart.UNDISPATCHED) { lifetime.pauseForInstall() }
        assertTrue(lifetime.paused.value)
        val release = lifetime.retire(this, { released -> encoder.await(); released(); file.await() }) {}
        val replacement = RecordingStateMachine<String>()
        assertEquals(RecordingPhase.STOPPING, replacement.phase(null, lifetime.retiring))
        encoder.complete(Unit)
        release.await()
        assertEquals(RecordingPhase.FINALIZING, replacement.phase(null, lifetime.retiring))
        assertFalse(install.isCompleted)
        assertFalse(lifetime.begin())
        file.complete(RecordingStage.PUBLISH)
        assertNull(install.await())
        assertEquals(RecordingCompletion(1, true), lifetime.completion.value)
        assertTrue(lifetime.begin())
        lifetime.retire(this, { released -> released(); RecordingStage.NONE }) {}.await()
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

    @Test fun queuedAndAttemptedAreNotWrittenEvenIfANewerTargetIsAlreadyQueued() {
        val internal = RecordingTarget(StorageLocation.INTERNAL, File("internal"))
        val usb = RecordingTarget(StorageLocation.USB, File("usb"))
        val dcim = RecordingTarget(StorageLocation.PUBLIC_DCIM, File("dcim"))
        val targets = SegmentDestinations(internal)
        targets.observe(-1, 0)
        assertNull(targets.active)
        val switch = targets.queue(usb)
        targets.observe(0, switch)
        assertEquals(internal, targets.active)
        assertEquals(usb, targets.attempt)
        val next = targets.queue(dcim)
        targets.observe(switch, next)
        assertEquals(internal, targets.previous)
        assertEquals(usb, targets.active)
        assertEquals(dcim, targets.pending)
        targets.observe(next, next)
        assertEquals(dcim, targets.active)
        assertNull(targets.pending)
    }
}
