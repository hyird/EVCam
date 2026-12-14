package io.github.hyird.evcam.service.avoidance

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ForegroundObservationTest {
    private class Watch(scope: TestScope) {
        val targets = mutableListOf<String?>()
        var reads = 0
        var read: () -> String? = { null }
        val observer = ForegroundObservation(
            sample = { reads++; read() },
            onResult = { targets += it },
        )
        val job = scope.backgroundScope.launch {
            observer.collect(StandardTestDispatcher(scope.testScheduler))
        }
    }

    @Test fun firstClearReleasesRecordingGateThenOnlyTransitionsReachMain() = runTest {
        val watch = Watch(this)
        advanceTimeBy(1_100)
        assertEquals(listOf<String?>(null), watch.targets)
        watch.read = { "Parking" }
        val before = watch.reads
        repeat(10) { watch.observer.refresh() }
        runCurrent()
        assertEquals(before + 1, watch.reads)
        advanceTimeBy(500)
        watch.read = { null }
        advanceTimeBy(500)
        assertEquals(listOf(null, "Parking", null), watch.targets)
    }

    @Test fun windowEventsDuringFirstSampleDoNotOverlapOrOverwriteParkingEntry() = runTest {
        val watch = Watch(this)
        watch.read = {
            repeat(10) { watch.observer.refresh() }
            watch.read = { null }
            "Parking"
        }
        runCurrent()
        assertEquals(listOf("Parking", null), watch.targets)
        assertEquals(2, watch.reads)
    }

    @Test fun aWindowChangeDuringAColdNegativeReadCannotBrieflyReleaseRecording() = runTest {
        val watch = Watch(this)
        watch.read = {
            backgroundScope.launch { watch.observer.refresh() }
            watch.read = { "Parking" }
            null
        }
        runCurrent()
        assertEquals(listOf("Parking"), watch.targets)
    }

    @Test fun cancellationDuringReadAndAfterDispatchCannotResumePollingOrAffectNewSession() = runTest {
        val watch = Watch(this)
        watch.read = { watch.job.cancel(); "Parking" }
        val next = Watch(this)
        next.read = { backgroundScope.launch { next.job.cancel() }; null }
        advanceTimeBy(2_000)
        assertTrue(watch.targets.isEmpty())
        assertTrue(next.targets.isEmpty())
        assertEquals(1, watch.reads)
        assertEquals(1, next.reads)
    }
}
