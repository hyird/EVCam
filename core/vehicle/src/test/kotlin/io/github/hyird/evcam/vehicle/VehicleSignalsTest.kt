package io.github.hyird.evcam.vehicle

import io.github.hyird.evcam.domain.settings.SettingsSnapshot.BlindSpot
import io.github.hyird.evcam.domain.settings.SettingsSnapshot.CustomKey
import io.github.hyird.evcam.domain.settings.SettingsSnapshot.SecondaryDisplay
import io.grpc.Status
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VehicleSignalsTest {
    private val turn = BlindSpot(
        enabled = true,
        turnSignalPropId = 83,
        windowMode = "floating",
        leftValue = 1,
        rightValue = 2,
        offValue = 0,
    )
    private val key = CustomKey(enabled = true, buttonPropId = 7)

    @Test fun inactiveAndDisabledNeverOpenATransport() = runTest {
        val f = Fixture(this)
        f.signals.configure(turn, key)
        f.drain()
        f.signals.configure(turn.copy(enabled = false), key.copy(enabled = false))
        f.signals.setActive(true)
        f.drain()
        assertTrue(f.streams.isEmpty())
    }

    @Test fun layoutChangesKeepDemandAndKeyEdgesAreNotLostToSlowUi() = runTest {
        val f = Fixture(this)
        val stream = f.start()
        f.signals.configure(
            turn.copy(windowMode = "small", secondaryDisplay = SecondaryDisplay(enabled = true, displayId = 42)),
            key,
        )
        f.signals.setActive(true)
        stream.emit(3, 5, 4, 0, 5, 0, 0, 5, 4, 0)
        testScheduler.runCurrent()
        assertEquals(1, stream.requests)
        assertTrue(f.output.isEmpty())
        f.drain()
        assertEquals(listOf("key", "key"), f.output)
        stream.emit(2, 5, 4, 0, 1, 2, 99)
        testScheduler.runCurrent()
        assertTrue(f.main.tasks.isEmpty())
        assertEquals(3, stream.requests)
        assertEquals(1, f.streams.size)
    }

    @Test fun disconnectClearsOverlayAndDoesNotReplayHeldKeyFromSnapshot() = runTest {
        val f = Fixture(this)
        val first = f.start()
        first.emit(2, 1, 1, 83, 5, 4, 0)
        f.drain()
        first.end(Status.UNAVAILABLE)
        f.drain()
        assertEquals(listOf("left:true", "key", "left:false"), f.output)
        f.advance(1_000)
        val second = f.streams.last()
        second.emit(2, 1, 1, 83, 5, 4, 0)
        f.drain()
        assertEquals(listOf("left:true", "key", "left:false", "left:true"), f.output)
        assertTrue(first.closed && !second.closed)
    }

    @Test fun lostStreamDrainsAcceptedKeysWithoutResurrectingPendingTurn() = runTest {
        val f = Fixture(this)
        val first = f.start()
        first.emit(2, 1, 2, 83, 5, 4, 0)
        testScheduler.runCurrent()
        first.end(Status.OK)
        f.drain()
        f.advance(1_000)
        assertEquals(listOf("key"), f.output)
        assertEquals(2, f.streams.size)
    }

    @Test fun quickSleepWakeRejectsOldUiSnapshotAndTransportCallbacks() = runTest {
        val f = Fixture(this)
        val first = f.start()
        f.advance(500)
        first.emit(2, 1, 2, 83, 5, 4, 0)
        testScheduler.runCurrent()
        f.signals.setActive(false)
        f.signals.setActive(true)
        f.drain()
        first.snapshotResults.trySend(Status.UNAVAILABLE)
        first.end(Status.OK)
        f.advance(2_000)
        assertTrue(f.output.isEmpty())
        assertTrue(first.closed && !first.snapshotPending)
        assertEquals(2, f.streams.size)
        assertEquals(1, first.snapshots)
        assertEquals(1, f.streams.last().snapshots)
    }

    @Test fun reconfigureDuringBackoffCancelsRetryAndConflatesSettings() = runTest {
        val f = Fixture(this)
        f.start().end(Status.CANCELLED)
        f.drain()
        f.signals.configure(turn.copy(leftValue = 3), key.copy(buttonPropId = 8))
        f.signals.configure(turn.copy(leftValue = 3), key.copy(buttonPropId = 9))
        f.advance(2_000)
        assertEquals(listOf(7, 9), f.streams.map { it.inputs.button })
        f.streams.last().emit(1, 1, 3, 83)
        f.drain()
        assertEquals(listOf("left:true"), f.output)
    }

    @Test fun transientSnapshotErrorsStopAfterThreeAttemptsWithoutRestartingTheStream() = runTest {
        val f = Fixture(this)
        val stream = f.start()
        for (attempt in 1..3) {
            f.advance(500L * attempt)
            assertTrue(stream.snapshotPending)
            stream.snapshotResults.send(Status.DEADLINE_EXCEEDED)
            f.drain()
        }
        f.advance(60_000)
        assertEquals(3, stream.snapshots)
        stream.emit(1, 5, 4, 0)
        f.drain()
        assertEquals(listOf("key"), f.output)
    }

    @Test fun failedStartupClosesPartialChannelAndSleepCancelsNextRetry() = runTest {
        val f = Fixture(this)
        f.failStartup = true
        val partial = f.start()
        assertTrue(partial.closed)
        f.failStartup = false
        f.advance(1_000)
        val connected = f.streams.last()
        assertEquals(1, connected.requests)
        connected.end(Status.UNAVAILABLE)
        f.drain()
        f.signals.setActive(false)
        f.advance(60_000)
        assertEquals(2, f.streams.size)
        assertTrue(connected.closed)
    }

    @Test fun failuresBackOffToACapAndPermanentErrorsStop() = runTest {
        val f = Fixture(this)
        f.start()
        for (wait in listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L)) {
            val failed = f.streams.last()
            failed.end(Status.UNAVAILABLE)
            f.advance(wait - 1)
            assertTrue(f.streams.last() === failed)
            f.advance(1)
            assertTrue(f.streams.last() !== failed)
        }
        f.streams.last().end(Status.PERMISSION_DENIED)
        f.advance(60_000)
        assertTrue(f.streams.all { it.closed })
    }

    @Test fun immediateServiceCancellationClosesBothRpcsAndInvalidatesQueuedUi() = runTest {
        val f = Fixture(this)
        val stream = f.start()
        f.advance(500)
        assertTrue(stream.snapshotPending)
        stream.emit(1, 5, 4, 0)
        testScheduler.runCurrent()
        f.signals.close()
        f.owner.cancel()
        f.signals.close()
        f.signals.setActive(true)
        f.signals.configure(turn, key)
        f.drain()
        assertTrue(f.output.isEmpty())
        assertTrue(f.streams.single().closed && !stream.snapshotPending)
    }

    private inner class Fixture(test: TestScope) {
        private val scheduler = test.testScheduler
        val main = PausedMain()
        val owner = CoroutineScope(test.backgroundScope.coroutineContext + main)
        val streams = mutableListOf<Stream>()
        val output = mutableListOf<String>()
        var failStartup = false
        val signals = VehicleSignals(
            owner,
            { side, on -> output.add("$side:$on") },
            { output.add("key") },
            StandardTestDispatcher(scheduler),
            { inputs, _ -> Stream(inputs, failStartup).also(streams::add) },
            {},
        )

        fun start(): Stream {
            signals.configure(turn, key)
            signals.setActive(true)
            drain()
            return streams.single()
        }

        fun drain() {
            scheduler.runCurrent()
            while (main.tasks.isNotEmpty()) {
                main.tasks.removeFirst().run()
                scheduler.runCurrent()
            }
        }

        fun advance(ms: Long) {
            scheduler.advanceTimeBy(ms)
            drain()
        }
    }

    private class PausedMain : CoroutineDispatcher() {
        val tasks = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.addLast(block)
        }
    }

    private class Stream(val inputs: VehicleInputs, private val failStartup: Boolean) : VehicleStream {
        private val batches = Channel<IntArray>(1)
        val snapshotResults = Channel<Status>(1)
        override var status: Status? = null
        var requests = 0
        var snapshots = 0
        var snapshotPending = false
        var closed = false

        fun emit(vararg data: Int) {
            check(batches.trySend(data).isSuccess)
        }

        fun end(result: Status) {
            status = result
            batches.close()
        }

        override fun start() {
            if (failStartup) throw Status.UNAVAILABLE.asRuntimeException()
        }

        override suspend fun next(): IntArray? {
            requests++
            return batches.receiveCatching().getOrNull()
        }

        override suspend fun snapshot(): Status {
            snapshots++
            snapshotPending = true
            return try {
                snapshotResults.receive()
            } finally {
                snapshotPending = false
            }
        }

        override fun close() {
            batches.cancel()
            closed = true
        }
    }
}
