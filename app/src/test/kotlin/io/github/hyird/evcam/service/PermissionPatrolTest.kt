package io.github.hyird.evcam.service

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PermissionPatrolTest {
    @Test fun screenOffCancelsTheActiveInspectionAndWakeStartsOneFreshInspection() = runTest {
        var active = 0
        val patrol = PermissionPatrol(backgroundScope, checkRoot = { true }) {
            active++
            try {
                awaitCancellation()
            } finally {
                active--
            }
        }
        patrol.start()
        patrol.start()
        runCurrent()
        assertEquals(1, active)
        patrol.stop()
        advanceTimeBy(60 * 60_000L)
        runCurrent()
        assertEquals(0, active)
        patrol.start()
        runCurrent()
        assertEquals(1, active)
    }

    @Test fun slowInspectionSkipsTicksWithoutBlockingRootOrQueuingWork() = runTest {
        val starts = mutableListOf<Long>()
        var roots = 0
        val patrol = PermissionPatrol(backgroundScope, checkRoot = { roots++; true }) {
            starts += testScheduler.currentTime
            delay(310_000L)
            true
        }
        patrol.start()
        advanceTimeBy(361_000L)
        assertEquals(listOf(0L, 360_000L), starts)
        assertEquals(2, roots)
        patrol.stop()
    }

    @Test fun permissionsKeepMinuteCadenceWhileOnlyRootBacksOff() = runTest {
        val roots = mutableListOf<Long>()
        val permissions = mutableListOf<Long>()
        val patrol = PermissionPatrol(backgroundScope, checkRoot = {
            roots += testScheduler.currentTime / 60_000L
            roots.size >= 4
        }) {
            permissions += testScheduler.currentTime
            delay(4_000)
            false
        }
        patrol.start()
        advanceTimeBy(66 * 60_000L)
        assertEquals((0L..65L).map { it * 60_000L }, permissions)
        assertEquals(listOf(0L, 10L, 30L, 60L, 65L), roots)
        patrol.stop()
    }
}
