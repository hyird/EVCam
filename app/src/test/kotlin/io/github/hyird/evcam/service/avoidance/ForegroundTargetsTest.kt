package io.github.hyird.evcam.service.avoidance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundTargetsTest {
    private val pkg = "com.geely.parking"
    private val parking = "$pkg.parking.ParkingActivity"
    private val memory = "$pkg.BlankHpaActivity"

    @Test fun classTargetsDoNotMatchOtherWindowsFromTheParkingPackage() {
        val targets = ForegroundTargets(listOf(parking, memory))
        assertNull(targets.match(pkg, "$pkg.SettingsActivity"))
        assertEquals(parking, targets.match(pkg, parking))
        assertEquals(memory, targets.match(pkg, memory))
        assertEquals(memory, targets.match(pkg, null))
        val flattened = "$pkg/.parking.ParkingActivity"
        assertEquals(flattened, ForegroundTargets(listOf(flattened)).match(pkg, parking))
    }

    @Test fun overlappingActivityQueriesRetainResumedTargetsButCannotUndoANewerPause() {
        val targets = ForegroundTargets(listOf(parking, memory))
        val initial = targets.startTime(100_000L)
        targets.activity(pkg, parking, 99_200L, true)
        targets.activity(pkg, memory, 99_500L, true)
        assertEquals(parking, targets.foregroundAt(100_000L))
        assertTrue(targets.startTime(100_500L) > initial)
        targets.activity(pkg, parking, 100_100L, false)
        targets.activity(pkg, parking, 99_200L, true)
        assertEquals(memory, targets.foregroundAt(100_500L))
        assertNull(targets.foregroundAt(170_000L))
    }

    @Test fun wallClockCorrectionCannotLeaveAFutureParkingEventActive() {
        val targets = ForegroundTargets(listOf(parking))
        targets.activity(pkg, parking, 800_000L, true)
        assertEquals(parking, targets.foregroundAt(800_500L))
        assertTrue(targets.startTime(200_000L) < 200_000L)
        assertNull(targets.foregroundAt(200_000L))
    }
}
