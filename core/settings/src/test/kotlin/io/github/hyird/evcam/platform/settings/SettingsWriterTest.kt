package io.github.hyird.evcam.platform.settings

import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsWriterTest {
    @Test
    fun criticalFenceAbsorbsEditsWithoutWaitingForTheDebounceWindow() = runTest {
        val writes = mutableListOf<SettingsRecord>()
        val writer = SettingsWriter(backgroundScope, SettingsLoad.Missing) { writes += it }
        writer.update { it.copy(storage = it.storage.copy(reservedGb = 10)) }
        advanceTimeBy(200)
        writer.update { it.copy(storage = it.storage.copy(reservedGb = 20)) }
        advanceTimeBy(200)
        assertTrue(writes.isEmpty())
        val commit = writer.commit { it.copy(runtime = it.runtime.copy(manualExitActive = true)) }
        runCurrent()
        val exit = writes.single()
        assertEquals(true, exit.snapshot.runtime.manualExitActive)
        assertEquals(20, exit.snapshot.storage.reservedGb)
        assertTrue(commit.await().isSuccess)
        writer.update { it.copy(storage = it.storage.copy(reservedGb = 30)) }
        advanceTimeBy(200)
        writer.update { it.copy(storage = it.storage.copy(reservedGb = 40)) }
        advanceTimeBy(200)
        assertEquals(listOf(exit), writes)
        advanceTimeBy(500)
        assertEquals(listOf(20, 40), writes.map { it.snapshot.storage.reservedGb })
        assertTrue(writes.last().snapshot.runtime.manualExitActive)
    }

    @Test
    fun inFlightEditAndExitNeverClobberNewerForegroundIntent() = runTest {
        val initial = SettingsRecord(62, SettingsSnapshot.All())
        val writes = mutableListOf<SettingsRecord>()
        val gates = List(3) { CompletableDeferred<Unit>() }
        val writer = SettingsWriter(backgroundScope, SettingsLoad.Loaded(initial)) { record ->
            val gate = gates[writes.size]
            writes += record
            gate.await()
        }
        writer.update { it.copy(fisheye = it.fisheye.copy(enabled = true)) }
        advanceTimeBy(500)
        val exit = writer.commit {
            it.copy(runtime = it.runtime.copy(manualExitActive = true, manualExitGeneration = 5))
        }
        val reopen = writer.commit { it.copy(runtime = it.runtime.copy(manualExitActive = false)) }
        val observed = async { reopen.await() }
        runCurrent()
        assertFalse(writer.flow.value.runtime.manualExitActive)
        assertEquals(5L, writer.flow.value.runtime.manualExitGeneration)
        assertFalse(writer.persistence.value.restartEnabled)
        assertEquals(listOf(63L), writes.map { it.revision })
        gates[0].complete(Unit)
        runCurrent()
        assertTrue(writes.last().snapshot.runtime.manualExitActive)
        assertFalse(writer.persistence.value.restartEnabled)
        gates[1].complete(Unit)
        runCurrent()
        assertTrue(exit.await().isSuccess)
        assertFalse(observed.isCompleted)
        assertFalse(writer.persistence.value.restartEnabled)
        assertFalse(writer.flow.value.runtime.manualExitActive)
        gates[2].complete(Unit)
        assertTrue(observed.await().isSuccess)
        assertTrue(writer.persistence.value.restartEnabled)
        assertEquals(listOf(63L, 64L, 65L), writes.map { it.revision })
        assertEquals(writer.flow.value, writes.last().snapshot)
        assertTrue(writes.last().snapshot.fisheye.enabled)
    }

    @Test
    fun failedTripFenceIsNotRolledBackOrAcknowledgedAndIdenticalIntentCanRetry() = runTest {
        val full = IOException("disk full")
        var persisted: SettingsRecord? = null
        var writable = false
        val writer = SettingsWriter(backgroundScope, SettingsLoad.Missing) {
            if (!writable) throw full
            persisted = it
        }
        val stop = writer.commit { it.copy(runtime = it.runtime.copy(tripBoot = 3, tripRecordingWanted = false)) }
        assertEquals(false, writer.flow.value.runtime.tripRecordingWanted)
        assertSame(full, stop.await().exceptionOrNull()?.cause)
        assertEquals(false, writer.flow.value.runtime.tripRecordingWanted)
        assertFalse(writer.persistence.value.restartEnabled)
        assertTrue(writer.persistence.value.failure is SettingsFailure.Write)
        writable = true
        val retry = writer.commit { it }
        assertFalse(writer.persistence.value.restartEnabled)
        assertTrue(retry.await().isSuccess)
        assertEquals(false, persisted?.snapshot?.runtime?.tripRecordingWanted)
        assertTrue(writer.persistence.value.restartEnabled)
    }

    @Test
    fun failedDelayedWriteBlocksRecoveryUntilALaterFullSnapshotSucceeds() = runTest {
        var writable = false
        var persisted: SettingsRecord? = null
        val writer = SettingsWriter(backgroundScope, SettingsLoad.Missing) { record ->
            if (!writable) throw SecurityException("storage inaccessible")
            persisted = record
        }
        writer.update { it.copy(storage = it.storage.copy(reservedGb = 18)) }
        advanceTimeBy(500)
        assertTrue(writer.persistence.value.failure is SettingsFailure.Write)
        assertFalse(writer.persistence.value.restartEnabled)
        writable = true
        val save = writer.commit { it.copy(runtime = it.runtime.copy(tripBoot = 4, tripRecordingWanted = true)) }
        assertFalse(writer.persistence.value.restartEnabled)
        assertTrue(save.await().isSuccess)
        assertEquals(18, persisted?.snapshot?.storage?.reservedGb)
        assertEquals(true, persisted?.snapshot?.runtime?.tripRecordingWanted)
        assertTrue(writer.persistence.value.restartEnabled)
    }

    @Test
    fun cancellingTheUiWaiterDoesNotCancelTheOrderedWrite() = runTest {
        val gate = CompletableDeferred<Unit>()
        var persisted: SettingsRecord? = null
        val writer = SettingsWriter(backgroundScope, SettingsLoad.Missing) {
            gate.await()
            persisted = it
        }
        val disable = writer.commit { it.copy(startup = it.startup.copy(autoStartOnBoot = false)) }
        val observer = async { disable.await() }
        runCurrent()
        observer.cancelAndJoin()
        gate.complete(Unit)
        runCurrent()
        assertEquals(false, persisted?.snapshot?.startup?.autoStartOnBoot)
        assertFalse(writer.persistence.value.restartEnabled)
    }

    @Test
    fun unreadableFilesSurviveBothKindsOfEditAndCannotEnableRestart() = runTest {
        for (reason in listOf(
            SettingsFailure.Corrupt("truncated"), SettingsFailure.NewerVersion(99), SettingsFailure.Read(IOException()),
        )) {
            val writer = SettingsWriter(backgroundScope, SettingsLoad.Protected(reason)) {
                error("Original file was overwritten")
            }
            assertFalse(writer.persistence.value.restartEnabled)
            writer.update { it.copy(recording = it.recording.copy(segmentMinutes = 5)) }
            advanceTimeBy(500)
            val enable = writer.commit { it.copy(startup = it.startup.copy(autoStartOnBoot = true)) }
            assertSame(reason, enable.await().exceptionOrNull())
            assertFalse(writer.persistence.value.restartEnabled)
            assertEquals(5, writer.flow.value.recording.segmentMinutes)
            assertTrue(writer.flow.value.startup.autoStartOnBoot)
        }
    }
}
