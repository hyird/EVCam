package io.github.hyird.evcam.service.keepalive

import io.github.hyird.evcam.domain.settings.SettingsSnapshot.RuntimeFence
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchRulesTest {
    @Test fun overlappingWakeSourcesCannotStarveBootOrBlockANewSession() {
        val gate = RestartGate()
        assertTrue(gate.admit(100, false))
        assertFalse(gate.admit(101, false))
        assertTrue(gate.admit(102, true))
        assertFalse(gate.admit(103, true))
        assertFalse(gate.admit(3101, false))
        assertTrue(gate.admit(3102, false))
        gate.reset()
        assertTrue(gate.admit(3103, false))
    }

    @Test
    fun processRecreationAndLateBootDeliveryCannotUndoExit() {
        val persistedBoot = 47
        assertTrue(LaunchRules.exitApplies(persistedBoot, currentBoot = 47))
        assertTrue(LaunchRules.exitApplies(persistedBoot, currentBoot = 47, bootCompleted = true))
        // Workers may run before the next boot broadcast arrives.
        assertFalse(LaunchRules.exitApplies(persistedBoot, currentBoot = 48))
    }

    @Test
    fun missingCounterRequiresRealBootNotQuickResume() {
        for ((stored, current) in listOf(-1 to -1, 14 to -1, -1 to 15)) {
            assertTrue(LaunchRules.exitApplies(stored, current))
            assertFalse(LaunchRules.exitApplies(stored, current, bootCompleted = true))
        }
    }

    @Test
    fun queuedRequestsFromAnEarlierSessionStayCancelledAfterManualReopen() {
        for (automatic in listOf(true, false)) {
            assertFalse(LaunchRules.accepts(true, 8, 8, automatic, restartEnabled = true))
            assertFalse(LaunchRules.accepts(false, 8, 7, automatic, restartEnabled = true))
            assertTrue(LaunchRules.accepts(false, 8, 8, automatic, restartEnabled = true))
        }
    }

    @Test
    fun lateExitConfirmationCannotStopAReopenedOrNewerSession() {
        val exit = RuntimeFence(manualExitActive = true, manualExitBoot = 4, manualExitGeneration = 8)
        val reopen = exit.copy(manualExitActive = false)
        val nextExit = exit.copy(manualExitGeneration = 9)
        assertFalse(LaunchRules.sameExit(exit, reopen))
        assertFalse(LaunchRules.sameExit(exit, nextExit))
        assertFalse(LaunchRules.sameExit(reopen, nextExit))
        assertTrue(LaunchRules.sameExit(exit, exit.copy(tripRecordingWanted = false)))
    }

    @Test
    fun disablingRestartRejectsStickyAndDelayedStartsButNotForegroundUse() {
        assertFalse(LaunchRules.accepts(false, 2, 2, automatic = true, restartEnabled = false))
        assertTrue(LaunchRules.accepts(false, 2, 2, automatic = false, restartEnabled = false))
    }
}
