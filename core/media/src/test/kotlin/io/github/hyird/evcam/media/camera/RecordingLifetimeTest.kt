package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.media.recording.RecordingStage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingLifetimeTest {
    @Test fun replacementCannotProbeBeforeProtectionCommitsAndFailedStartIsNotAnOldDrainFailure() = runTest {
        val lifetime = RecordingLifetime {}
        assertTrue(lifetime.begin())
        lifetime.retire(this, { release ->
            release()
            RecordingStage.PUBLISH
        }) {
            assertFalse(lifetime.available)
            assertFalse(lifetime.begin())
        }.await()
        assertTrue(lifetime.begin())
        val install = async(start = CoroutineStart.UNDISPATCHED) { lifetime.pauseForInstall() }
        // The new writer never started. The previous session's failure does not belong to this install.
        lifetime.end()
        requireNotNull(install.await()).use { assertFalse(lifetime.begin()) }
        assertTrue(lifetime.available)
    }

    @Test fun commandsContinueWhileEncoderRetiresAndEglCanCloseBeforeTheFile() = runTest {
        val events = mutableListOf<String>()
        val lifetime = RecordingLifetime { events.add(if (it) "busy" else "idle") }
        val encoder = CompletableDeferred<Unit>()
        val disk = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<RecordingStage>()
        val queue = CameraMailbox()
        assertTrue(lifetime.begin())
        val released = lifetime.retire(this, { release ->
            events.add("detach")
            encoder.await()
            events.add("encoder")
            release()
            disk.await()
            events.add("publish")
            RecordingStage.PUBLISH
        }) { finished.complete(it) }
        queue.send { events.add("preview") }
        queue.receive(Long.MAX_VALUE)
        assertFalse(released.isCompleted)
        assertEquals(listOf("busy", "detach", "preview"), events)
        encoder.complete(Unit)
        released.await()
        events.add("egl")
        assertFalse(lifetime.begin())
        assertFalse(finished.isCompleted)
        disk.complete(Unit)
        assertEquals(RecordingStage.PUBLISH, finished.await())
        assertEquals(listOf("busy", "detach", "preview", "encoder", "egl", "publish", "idle"), events)
        assertTrue(lifetime.begin())
        lifetime.end()
    }

    @Test fun slowEncoderStillGatesEglButNotDiskPublication() = runTest {
        val lifetime = RecordingLifetime {}
        val encoder = CompletableDeferred<Unit>()
        val disk = CompletableDeferred<Unit>()
        val slow = CompletableDeferred<Unit>()
        assertTrue(lifetime.begin())
        val released = lifetime.retire(this, { release ->
            encoder.await()
            release()
            disk.await()
            RecordingStage.NONE
        }) {}
        val close = launch { released.awaitEncoderRelease { slow.complete(Unit) } }
        slow.await()
        testScheduler.runCurrent()
        assertFalse(close.isCompleted)
        encoder.complete(Unit)
        close.join()
        assertFalse(lifetime.available)
        disk.complete(Unit)
        testScheduler.runCurrent()
        assertTrue(lifetime.available)
    }

    @Test fun serviceCancellationDuringOrBeforeRetirementCannotAbandonTheWriter() = runTest {
        for (cancelFirst in listOf(true, false)) {
            val control = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
            val activity = mutableListOf<Boolean>()
            val lifetime = RecordingLifetime { activity += it }
            assertTrue(lifetime.begin())
            val unblock = CompletableDeferred<Unit>()
            val done = CompletableDeferred<RecordingStage>()
            if (cancelFirst) control.cancel()
            val released = lifetime.retire(control, { release ->
                unblock.await()
                release()
                RecordingStage.NONE
            }) { done.complete(it) }
            control.cancel()
            assertFalse(lifetime.available)
            launch { unblock.complete(Unit) }
            released.await()
            assertEquals(RecordingStage.NONE, done.await())
            assertTrue(lifetime.available)
            assertEquals(listOf(true, false), activity)
        }
    }

    @Test fun failureBeforeReleaseCallbackStillUnblocksInputsAndResetsLifetime() = runTest {
        val control = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
        val activity = mutableListOf<Boolean>()
        val lifetime = RecordingLifetime { activity += it }
        assertTrue(lifetime.begin())
        val done = CompletableDeferred<RecordingStage>()
        val released = lifetime.retire(control, {
            throw IllegalStateException("stop failed")
        }) { done.complete(it) }
        released.await()
        assertEquals(RecordingStage.CODEC, done.await())
        assertTrue(lifetime.available)
        assertEquals(listOf(true, false), activity)
        control.cancel()
    }
}
