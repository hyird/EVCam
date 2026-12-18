package io.github.hyird.evcam.platform.settings

import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsStoreTest {
    @Test fun cancellingAColdStartWaiterDoesNotExposeDefaultsOrRestartTheRead() = runTest {
        val saved = SettingsSnapshot.All(runtime = SettingsSnapshot.RuntimeFence(
            manualExitActive = true, manualExitGeneration = 7,
        ))
        val bytes = ByteArrayOutputStream().also { SettingsCodec.encode(SettingsRecord(12, saved), it) }.toByteArray()
        var reads = 0
        val store = SettingsStore(
            scope = backgroundScope,
            open = { reads++; bytes.inputStream() },
            persist = { error("Cold start must not rewrite settings") },
            reportFailure = { throw it },
        )
        val page = async(start = CoroutineStart.UNDISPATCHED) { store.initialize() }
        val service = async(start = CoroutineStart.UNDISPATCHED) { store.initialize() }
        assertFalse(page.isCompleted)
        assertFalse(service.isCompleted)
        page.cancel()
        runCurrent()
        service.await()
        assertEquals(saved.runtime, store.flow.value.runtime)
        assertEquals(saved.runtime, store.persistence.value.runtime)
        store.initialize()
        assertEquals(1, reads)
    }

    @Test fun unreadableOwnerCannotWriteOrDisableAnotherOwnersPersistence() = runTest {
        val denied = IOException("settings volume unavailable")
        val failures = mutableListOf<SettingsFailure>()
        val protected = SettingsStore(
            scope = backgroundScope,
            open = { throw denied },
            persist = { error("Unreadable file was overwritten") },
            reportFailure = { failures += it },
        )
        val writes = mutableListOf<SettingsRecord>()
        val writable = SettingsStore(
            scope = backgroundScope,
            open = { null },
            persist = { writes += it },
            reportFailure = { throw it },
        )
        runCurrent()
        protected.initialize()
        writable.initialize()
        val failure = failures.single()
        assertTrue(failure is SettingsFailure.Read)
        assertSame(denied, failure.cause)
        assertFalse(protected.current.startup.autoStartOnBoot)
        protected.update { it.copy(storage = it.storage.copy(reservedGb = 30)) }
        advanceTimeBy(500)
        val enable = protected.commit { it.copy(startup = it.startup.copy(autoStartOnBoot = true)) }
        assertSame(failure, enable.await().exceptionOrNull())
        val saved = writable.commit { it.copy(storage = it.storage.copy(reservedGb = 11)) }
        runCurrent()
        assertTrue(saved.await().isSuccess)
        assertEquals(11, writes.single().snapshot.storage.reservedGb)
        assertTrue(writable.persistence.value.restartEnabled)
        assertEquals(30, protected.current.storage.reservedGb)
        assertFalse(protected.persistence.value.restartEnabled)
    }
}
