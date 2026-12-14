package io.github.hyird.evcam.media.camera

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class CameraMailboxTest {
    @Test fun onlyLatestCorrectionSurvivesButEjectsAndLeaseChangesStayOrdered() = runTest {
        val queue = CameraMailbox()
        val events = mutableListOf<String>()
        val eject: suspend () -> Unit = { events.add("eject") }
        queue.send { events.add("attach") }
        queue.send(0) { events.add("old") }
        queue.send(action = eject)
        queue.send { events.add("detach") }
        queue.send { events.add("reattach") }
        queue.send(1) { events.add("right") }
        repeat(200) { value -> queue.send(0) { events.add("left:$value") } }
        queue.send(action = eject)
        queue.receive(Long.MAX_VALUE)
        assertEquals(listOf("attach", "eject", "detach", "reattach", "right", "left:199", "eject"), events)
    }

    @Test fun teardownCancelsQueuedWorkEvenWhenACommandHasSuspended() = runTest {
        val queue = CameraMailbox()
        val opening = CompletableDeferred<Unit>()
        val held = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        queue.send {
            opening.complete(Unit)
            try { held.await() } finally { events.add("release") }
        }
        queue.send { events.add("start") }
        val job = launch { queue.receive(Long.MAX_VALUE) }
        opening.await()
        queue.send { events.add("late") }
        job.cancelAndJoin()
        assertEquals(listOf("release"), events)
    }

    @Test fun eventsQueuedDuringAnOpenAreDeliveredAfterItAndIdlePollsDoNotReplayThem() = runTest {
        val queue = CameraMailbox()
        val events = mutableListOf<String>()
        val opened = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        queue.send {
            opened.complete(Unit)
            resume.await()
            events.add("opened")
        }
        val job = launch { repeat(3) { queue.receive(250) } }
        opened.await()
        queue.send { events.add("eject") }
        queue.send { events.add("mount") }
        resume.complete(Unit)
        job.join()
        assertEquals(listOf("opened", "eject", "mount"), events)
    }
}
