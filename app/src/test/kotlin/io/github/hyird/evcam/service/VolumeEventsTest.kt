package io.github.hyird.evcam.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VolumeEventsTest {
    private val a = "/storage/ABCD-1234"
    private val b = "/storage/EEFF-5678"
    private val actions = mutableListOf<String>()

    private fun events(scope: CoroutineScope, verify: suspend (String) -> Boolean = { true }) = VolumeEvents(
        scope,
        verifyMount = { actions += "verify:$it"; verify(it) },
        onChange = { actions += if (it == null) "mount" else "eject:$it" },
        recover = { actions += "recover" },
        refresh = { actions += "refresh" },
    )

    @Test fun removalBurstCancelsMountButDeliversEveryEjectImmediately() = runTest {
        val events = events(backgroundScope)
        events.receive("/mnt/media_rw/abcd-1234/", mounted = true)
        advanceTimeBy(300)
        events.receive("$a/.", mounted = false)
        events.receive("$a/", mounted = false)
        assertEquals(listOf("eject:$a", "eject:$a"), actions)
        advanceTimeBy(500)
        assertEquals(listOf("eject:$a", "eject:$a", "refresh"), actions)
    }

    @Test fun remountReplacesRefreshAndOnlyVerifiesLastMount() = runTest {
        val events = events(backgroundScope)
        events.receive(a, mounted = true)
        events.receive(a, mounted = false)
        events.receive(a, mounted = true)
        advanceTimeBy(300)
        events.receive("$a/", mounted = true)
        advanceTimeBy(300)
        assertEquals(listOf("eject:$a"), actions)
        advanceTimeBy(100)
        assertEquals(listOf("eject:$a", "verify:$a", "mount", "recover"), actions)
    }

    @Test fun unrelatedEjectCannotDelayOrSuppressAnotherVolume() = runTest {
        val events = events(backgroundScope)
        events.receive(a, mounted = true)
        events.receive(b, mounted = true)
        advanceTimeBy(300)
        events.receive(b, mounted = false)
        advanceTimeBy(100)
        assertEquals(listOf("eject:$b", "verify:$a", "mount", "recover"), actions)
        advanceTimeBy(300)
        assertEquals(listOf("eject:$b", "verify:$a", "mount", "recover", "refresh"), actions)
    }

    @Test fun failedVerificationCannotResetBackoffOrRecover() = runTest {
        val events = events(backgroundScope) { false }
        events.receive(a, mounted = true)
        advanceTimeBy(400)
        assertEquals(listOf("verify:$a", "refresh"), actions)
    }

    @Test fun staleSuccessfulProbeCannotPublishOrRemoveItsReplacement() = runTest {
        val events = events(backgroundScope) {
            withContext(NonCancellable) { delay(200) }
            true
        }
        events.receive(a, mounted = true)
        advanceTimeBy(400)
        events.receive(a, mounted = false)
        events.receive(a, mounted = true)
        advanceTimeBy(200)
        events.receive(a, mounted = false)
        advanceTimeBy(600)
        assertEquals(listOf("verify:$a", "eject:$a", "eject:$a", "refresh"), actions)
    }

    @Test fun closeCancelsInFlightVerificationAndPendingRefresh() = runTest {
        var cancelled = false
        val events = events(backgroundScope) {
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        events.receive(a, mounted = true)
        advanceTimeBy(400)
        events.receive(b, mounted = false)
        events.close()
        runCurrent()
        assertTrue(cancelled)
        events.receive(a, mounted = true)
        advanceTimeBy(500)
        assertEquals(listOf("verify:$a", "eject:$b"), actions)
    }
}
