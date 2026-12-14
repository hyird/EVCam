package io.github.hyird.evcam.service.display

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayPowerStateTest {
    @Test fun offOvertakesQueuedWakeButDoesNotOverrideTheNextServiceInstance() {
        synchronized(DisplayPowerState) {
            DisplayPowerState.updateFromAction(DisplayPowerActions.ECARX_DISPLAY_ON)
            DisplayPowerState.updateFromAction(DisplayPowerActions.ECARX_DISPLAY_OFF)
            val cold = DisplayPowerState.initialValue(systemInteractive = true)
            val recreated = DisplayPowerState.initialValue(systemInteractive = true)
            assertFalse(cold)
            assertTrue(recreated)
        }
    }
}
