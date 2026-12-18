package io.github.hyird.evcam.media.camera

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class CameraMailboxTest {
    @Test fun inputTimeoutDoesNotIncludeDeepSleepAndPendingEventsBeatDeadlines() = runTest {
        val input = InputMonitor()
        val none = Long.MAX_VALUE
        input.opened(10, 0)
        input.observe(90, true, 1)
        input.observe(3_090, false, 1)
        val resumed = 86_403_090L
        val confirm = controlDeadline(resumed, 3_090, input.deadlineMs, none, none)
        assertEquals(resumed + 250, confirm)
        assertEquals(resumed + 36, controlDeadline(resumed, 3_090, input.deadlineMs, resumed + 58, resumed + 36))
        val mailbox = CameraMailbox()
        launch {
            delay(100)
            mailbox.send { input.observe(3_190, true, 2) }
        }
        mailbox.receive(confirm - resumed)
        assertEquals(100L, testScheduler.currentTime)
        assertEquals(true, input.live)
        assertEquals(resumed + 1_100, controlDeadline(resumed + 100, 3_190, input.deadlineMs, none, none))
        // A queued stop must be consumed even if a storage or retry deadline already elapsed.
        var requested = true
        mailbox.send { requested = false }
        mailbox.receive(-1)
        assertEquals(false, requested)
    }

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
