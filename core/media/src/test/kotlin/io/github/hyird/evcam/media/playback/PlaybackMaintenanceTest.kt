package io.github.hyird.evcam.media.playback

import io.github.hyird.evcam.domain.storage.PlaybackEditResult
import io.github.hyird.evcam.media.playback.PlaybackMaintenance.Refresh
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PlaybackMaintenanceTest {
    @Test fun closingDuringSaveDetachesResultsButPreservesAcceptedDeleteAndEditOrder() = runTest {
        val queue = PlaybackRequests(this, StandardTestDispatcher(testScheduler), 4) { throw it }
        val operations = mutableListOf<String>()
        lateinit var save: Job
        lateinit var delete: Job
        save = launch(start = CoroutineStart.UNDISPATCHED) {
            queue.edit {
                save.cancel()
                delete.cancel()
                operations.add("saved")
                PlaybackEditResult.APPLIED
            }
            operations.add("save callback")
        }
        launch(start = CoroutineStart.UNDISPATCHED) {
            queue.read { operations.add("scan") }
            operations.add("scan callback")
        }.cancel()
        delete = launch(start = CoroutineStart.UNDISPATCHED) {
            queue.edit {
                operations.add("deleted")
                PlaybackEditResult.APPLIED
            }
            operations.add("delete callback")
        }
        val reopened = queue.read { operations.last() }
        save.join()
        delete.join()
        assertEquals("deleted", reopened)
        assertEquals(listOf("saved", "deleted"), operations)
    }

    @Test fun saturationRejectsBeforeMutationAndStorageFailureReleasesCapacity() = runTest {
        val errors = mutableListOf<Exception>()
        val queue = PlaybackRequests(this, StandardTestDispatcher(testScheduler), 1) { errors.add(it) }
        val fault = IOException("unmounted")
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            assertEquals(PlaybackEditResult.IO, queue.edit { throw fault })
        }
        assertEquals(PlaybackEditResult.IO, queue.edit { error("rejected delete must not run") })
        first.join()
        assertEquals(PlaybackEditResult.STALE, queue.edit { PlaybackEditResult.STALE })
        assertEquals(listOf(fault), errors)
    }

    @Test fun indexHintsCannotSuppressDiscoveryOfUnindexedRecordingsWhileRecording() {
        val state = PlaybackMaintenance()
        assertTrue(state.requestRefresh(Refresh.PERIODIC, 1))
        state.recordingActive = true
        assertFalse(state.requestRefresh(Refresh.INDEX, 2))
        assertEquals(Refresh.INDEX, state.beginRefresh(3))
        state.finishRefresh()
        assertFalse(state.requestRefresh(Refresh.PERIODIC, 4))
    }

    @Test fun recoveryUpgradesPendingRefreshAndAMountDuringRepairGetsOneMorePass() = runTest {
        val state = PlaybackMaintenance()
        assertTrue(state.requestRefresh(Refresh.PERIODIC, 1))
        assertTrue(state.requestRecovery())
        assertFalse(state.requestRecovery())
        state.beginRecovery()
        assertTrue(state.requestRecovery())
        assertFalse(state.requestRecovery())
        assertFalse(state.finishRecovery())
        state.beginRecovery()
        assertTrue(state.finishRecovery())
        assertFalse(state.requestRefresh(Refresh.RECOVERY, 2))
        assertEquals(Refresh.RECOVERY, state.beginRefresh(3))
        assertTrue(state.requestRefresh(Refresh.RECOVERY, 4))
        state.finishRefresh()
        assertEquals(Refresh.RECOVERY, state.beginRefresh(5))
    }

    @Test fun interruptedRecoveryWaitsForTheLastStopAndCoalescesNewMounts() = runTest {
        val state = PlaybackMaintenance()
        assertTrue(state.requestRecovery())
        state.beginRecovery()
        state.recordingActive = true
        assertFalse(state.finishRecovery())
        assertTrue(state.requestRecovery())
        val retry = launch(start = CoroutineStart.UNDISPATCHED) { state.beginRecovery() }
        assertFalse(retry.isCompleted)
        assertFalse(state.requestRecovery())
        state.recordingActive = false
        state.recordingActive = true
        testScheduler.runCurrent()
        assertFalse(retry.isCompleted)
        state.recordingActive = false
        retry.join()
        assertTrue(state.finishRecovery())
    }

    @Test fun cancellingAParkedRecoveryReleasesTheQueueForTheNextMount() = runTest {
        val state = PlaybackMaintenance()
        state.recordingActive = true
        assertTrue(state.requestRecovery())
        val parked = launch(start = CoroutineStart.UNDISPATCHED) { state.beginRecovery() }
        parked.cancel()
        parked.join()
        state.recordingActive = false
        assertTrue(state.requestRecovery())
        state.beginRecovery()
        assertTrue(state.finishRecovery())
    }

    @Test fun failedWriterStartupBeforeNativeRecoveryReturnsStillRequiresAFreshPass() = runTest {
        val state = PlaybackMaintenance()
        assertTrue(state.requestRecovery())
        state.beginRecovery()
        state.recordingActive = true
        state.recordingActive = false
        assertFalse(state.finishRecovery())
        assertTrue(state.requestRecovery())
        state.beginRecovery()
        assertTrue(state.finishRecovery())
    }

    @Test fun periodicRefreshRechecksRecordingAndRecentForegroundScanAtExecution() {
        val state = PlaybackMaintenance()
        assertTrue(state.requestRefresh(Refresh.PERIODIC, 1))
        state.recordingActive = true
        assertNull(state.beginRefresh(2))
        state.recordingActive = false
        assertTrue(state.requestRefresh(Refresh.PERIODIC, 3))
        state.scanned(4)
        assertNull(state.beginRefresh(5))
        assertFalse(state.requestRefresh(Refresh.PERIODIC, 60_003))
        assertTrue(state.requestRefresh(Refresh.PERIODIC, 60_004))
        assertEquals(Refresh.PERIODIC, state.beginRefresh(60_005))
        assertFalse(state.requestRefresh(Refresh.PERIODIC, 60_006))
        state.finishRefresh() // A failed scan does not start another cooldown.
        assertTrue(state.requestRefresh(Refresh.PERIODIC, 60_007))
    }

    @Test fun repeatedSegmentEventsDrainOnceAndOverflowRequiresReconciliation() {
        val queue = PendingSegments()
        assertTrue(queue.offer("first"))
        repeat(500) { assertFalse(queue.offer("first")) }
        val repeated = queue.drain()
        assertFalse(repeated.rescan)
        assertEquals(listOf("first"), repeated.paths.toList())
        assertTrue(queue.offer("another"))
        repeat(500) { assertFalse(queue.offer("segment-$it")) }
        assertTrue(queue.drain().rescan)
        assertTrue(queue.offer("last"))
        val next = queue.drain()
        assertFalse(next.rescan)
        assertEquals(listOf("last"), next.paths.toList())
    }
}
