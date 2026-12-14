package io.github.hyird.evcam.service.display

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EcarxPowerEventsTest {
    private class Source(scope: TestScope, on: Boolean = true) {
        val listener = Any()
        val edges = mutableListOf<Boolean>()
        var read: () -> Int? = { 0 }
        val events = EcarxPowerEvents(
            scope.backgroundScope, StandardTestDispatcher(scope.testScheduler), on,
            readState = { read() },
            onChange = { powerOn, _ -> edges += powerOn },
        )
        val ticket = requireNotNull(events.connect(listener))
        fun signal(state: Int) = events.callback(listener, state)
    }

    @Test fun repeatedOffDoesNotStarveConfirmationAndFastWakeThenOffKeepsBothEdges() = runTest {
        val source = Source(this, on = false)
        source.signal(2)
        source.signal(2)
        source.signal(0)
        advanceTimeBy(500)
        source.signal(1)
        source.signal(0)
        advanceTimeBy(300)
        assertEquals(listOf(true), source.edges)
        runCurrent()
        source.signal(1)
        advanceTimeBy(1_000)
        assertEquals(listOf(true, false), source.edges)
    }

    @Test fun wakeDuringInitialQueryOrConfirmationInvalidatesThatReadEvenWhenAlreadyOn() = runTest {
        val source = Source(this)
        source.read = { source.events.broadcast(true); 0 }
        source.events.query(source.ticket)
        advanceTimeBy(1_000)
        source.signal(0)
        source.read = { source.signal(2); null }
        advanceTimeBy(1_000)
        assertTrue(source.edges.isEmpty())
    }

    @Test fun queuedOffCannotUndoWakeOrStealTheNextOff() = runTest {
        val source = Source(this)
        source.signal(0)
        source.read = {
            // A screen event is already queued on main while the confirmation returns from IO.
            backgroundScope.launch { source.events.broadcast(true); source.signal(1) }
            0
        }
        advanceTimeBy(1_000)
        assertTrue(source.edges.isEmpty())
        source.read = { null }
        advanceTimeBy(1_000)
        assertEquals(listOf(false), source.edges)
    }

    @Test fun shutdownRebindAndCloseFenceOldCallbacksAndAlreadyDispatchedWork() = runTest {
        val source = Source(this)
        source.events.broadcast(false)
        source.read = { 2 }
        source.events.query(source.ticket)
        runCurrent()
        assertTrue(source.edges.isEmpty())
        source.signal(2)
        val next = Any()
        source.events.connect(next)
        source.signal(2)
        runCurrent()
        assertTrue(source.edges.isEmpty())
        source.events.callback(next, 2)
        source.events.close()
        assertNull(source.events.connect(Any()))
        runCurrent()
        assertTrue(source.edges.isEmpty())
    }

    @Test fun disconnectionDuringConfirmationCannotUseTheOldOffAsFallback() = runTest {
        val source = Source(this)
        source.signal(1)
        source.read = { source.events.connect(null); null }
        advanceTimeBy(1_000)
        assertTrue(source.edges.isEmpty())
    }

    @Test fun deathOfAnOldBinderCannotInvalidateTheReplacement() = runTest {
        val source = Source(this, on = false)
        val next = Any()
        source.events.connect(next)
        source.events.disconnect(source.listener)
        source.events.callback(next, 2)
        runCurrent()
        assertEquals(listOf(true), source.edges)
    }

    @Test fun scopeCancellationAbortsDebounceWithoutStartingAnotherRead() = runTest {
        val session = Job(backgroundScope.coroutineContext.job)
        val owner = Any()
        var reads = 0
        val events = EcarxPowerEvents(
            CoroutineScope(backgroundScope.coroutineContext + session), StandardTestDispatcher(testScheduler), true,
            readState = { reads++; 0 },
            onChange = { _, _ -> error("closed session emitted a power transition") },
        )
        events.connect(owner)
        events.callback(owner, 0)
        advanceTimeBy(500)
        session.cancel()
        advanceTimeBy(1_000)
        assertEquals(0, reads)
    }

    @Test fun confirmationThatFindsDisplayOnDropsTheOffCandidate() = runTest {
        val source = Source(this)
        source.read = { 2 }
        source.signal(1)
        advanceTimeBy(1_000)
        assertTrue(source.edges.isEmpty())
        source.read = { 1 }
        source.signal(0)
        advanceTimeBy(1_000)
        assertEquals(listOf(false), source.edges)
    }
}
