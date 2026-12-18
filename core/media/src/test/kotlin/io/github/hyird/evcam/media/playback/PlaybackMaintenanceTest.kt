package io.github.hyird.evcam.media.playback

import io.github.hyird.evcam.domain.storage.PlaybackEditResult
import io.github.hyird.evcam.media.playback.PlaybackMaintenance.Refresh
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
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
        var recording = false
        val state = PlaybackMaintenance { recording }
        assertTrue(state.requestRefresh(Refresh.PERIODIC, 1))
        recording = true
        assertFalse(state.requestRefresh(Refresh.INDEX, 2))
        assertEquals(Refresh.INDEX, state.beginRefresh(3))
        state.finishRefresh()
        assertFalse(state.requestRefresh(Refresh.PERIODIC, 4))
    }

    @Test fun recoveryUpgradesPendingRefreshAndAMountDuringRepairGetsOneMorePass() = runTest {
        lateinit var recovery: RecoveryCoordinator
        val state = PlaybackMaintenance { recovery.busy }
        val repaired = mutableListOf<Int>()
        var volume = 1
        recovery = RecoveryCoordinator(this, recoverFiles = {
            repaired += volume
            if (volume == 1) {
                volume = 2
                repeat(200) { recovery.request() }
            }
        }, settled = {
            assertFalse(state.requestRefresh(Refresh.RECOVERY, 2))
        }, report = { throw it })
        assertTrue(state.requestRefresh(Refresh.PERIODIC, 1))
        repeat(200) { recovery.request() }
        testScheduler.runCurrent()
        assertEquals(listOf(1, 2), repaired)
        assertEquals(Refresh.RECOVERY, state.beginRefresh(3))
        assertTrue(state.requestRefresh(Refresh.RECOVERY, 4))
        state.finishRefresh()
        assertEquals(Refresh.RECOVERY, state.beginRefresh(5))
    }

    @Test fun interruptedRecoveryWaitsForTheLastStopAndCoalescesNewMounts() = runTest {
        val results = mutableListOf<String>()
        lateinit var recovery: RecoveryCoordinator
        recovery = RecoveryCoordinator(this, recoverFiles = {
            results += "repair"
            if (results.size == 1) recovery.recordingActive = true
        }, settled = { results += "refresh" }, report = { throw it })
        recovery.request()
        testScheduler.runCurrent()
        repeat(200) { recovery.request() }
        recovery.recordingActive = false
        recovery.recordingActive = true
        testScheduler.runCurrent()
        assertEquals(listOf("repair"), results)
        recovery.recordingActive = false
        testScheduler.runCurrent()
        assertEquals(listOf("repair", "repair", "refresh"), results)
        assertFalse(recovery.busy)
    }

    @Test fun cancellingAParkedRecoveryReleasesTheQueueForTheNextMount() = runTest {
        val owner = Job()
        val results = mutableListOf<String>()
        val recovery = RecoveryCoordinator(CoroutineScope(coroutineContext + owner),
            { results += "repair" }, { results += "refresh" }, { throw it })
        recovery.recordingActive = true
        recovery.request()
        testScheduler.runCurrent()
        owner.cancelChildren()
        testScheduler.runCurrent()
        recovery.recordingActive = false
        assertFalse(recovery.busy)
        recovery.request()
        testScheduler.runCurrent()
        assertEquals(listOf("repair", "refresh"), results)
        owner.complete()
    }

    @Test fun failedWriterStartupBeforeNativeRecoveryReturnsStillRequiresAFreshPass() = runTest {
        lateinit var recovery: RecoveryCoordinator
        var passes = 0
        var refreshedAt = 0
        recovery = RecoveryCoordinator(this, recoverFiles = {
            if (++passes == 1) {
                recovery.recordingActive = true
                recovery.recordingActive = false
            }
        }, settled = { refreshedAt = passes }, report = { throw it })
        recovery.request()
        testScheduler.runCurrent()
        assertEquals(2, refreshedAt)
    }

    @Test fun unmountDuringRepairRefreshesPartialResultsAndDoesNotSuppressNextMount() = runTest {
        var mounted = false
        val events = mutableListOf<String>()
        val recovery = RecoveryCoordinator(this, recoverFiles = {
            if (!mounted) throw IOException("unmounted")
            events += "repaired"
        }, settled = { events += "refresh" }, report = { events += it.message!! })
        recovery.request()
        testScheduler.runCurrent()
        assertFalse(recovery.busy)
        mounted = true
        recovery.request()
        testScheduler.runCurrent()
        assertEquals(listOf("unmounted", "refresh", "repaired", "refresh"), events)
    }

    @Test fun periodicRefreshRechecksRecordingAndRecentForegroundScanAtExecution() {
        var recording = false
        val state = PlaybackMaintenance { recording }
        assertTrue(state.requestRefresh(Refresh.PERIODIC, 1))
        recording = true
        assertNull(state.beginRefresh(2))
        recording = false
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
