package io.github.hyird.evcam.vehicle

import io.github.hyird.evcam.domain.settings.SettingsSnapshot.BlindSpot
import io.github.hyird.evcam.domain.settings.SettingsSnapshot.CustomKey
import io.github.hyird.evcam.vehicle.VehicleAction.KEY
import io.github.hyird.evcam.vehicle.VehicleAction.LEFT
import io.github.hyird.evcam.vehicle.VehicleAction.OFF
import io.github.hyird.evcam.vehicle.VehicleAction.RIGHT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleEventsTest {
    private val turn = BlindSpot(
        enabled = true,
        turnSignalPropId = 83,
        leftValue = 1,
        rightValue = 2,
        offValue = 0,
    )
    private val key = CustomKey(enabled = true, buttonPropId = 7)
    private val events = VehicleEvents()

    @Test fun oneEdgePerChangeAcrossBatchesAndReconnects() {
        events.configure(VehicleInputs.from(turn, key))
        assertEquals(listOf(LEFT, KEY), events.accept(intArrayOf(3, 1, 1, 83, 1, 2, 99, 5, 4, 0)))
        events.configure(VehicleInputs.from(turn.copy(hideDelaySeconds = 5), key))
        assertEquals(listOf(RIGHT), events.accept(intArrayOf(3, 1, 1, 83, 5, 4, 0, 1, 2, 83)))
        assertTrue(events.disconnected())
        assertEquals(listOf(RIGHT), events.accept(intArrayOf(2, 1, 2, 83, 5, 4, 0)))
        assertEquals(listOf(OFF, KEY), events.accept(intArrayOf(3, 1, 0, 83, 5, 0, 0, 5, 4, 0)))
    }

    @Test fun turnsCanCollapseButNeverAcrossDistinctKeyPresses() {
        events.configure(VehicleInputs.from(turn, key))
        assertTrue(events.accept(intArrayOf(3, 1, 1, 83, 1, 2, 83, 1, 0, 83)).isEmpty())
        val batch = intArrayOf(8, 1, 1, 83, 5, 4, 0, 5, 4, 0, 1, 2, 83, 5, 0, 0, 5, 4, 0, 1, 0, 83, 1, 9, 83)
        assertEquals(listOf(LEFT, KEY, RIGHT, KEY, OFF), events.accept(batch))
    }

    @Test fun disabledInputsAndTruncatedBatchesCannotGenerateActions() {
        assertNull(VehicleInputs.from(turnConfig = null, buttonPropId = null))
        assertNull(VehicleInputs.from(turn.copy(enabled = false), key.copy(enabled = false)))

        events.configure(VehicleInputs.from(turn, key.copy(enabled = false)))
        assertTrue(events.accept(intArrayOf(2, 1, 2, 83, 1, 0)).isEmpty())
        assertEquals(listOf(LEFT), events.accept(intArrayOf(2, 1, 1, 83, 5, 4, 0)))

        events.configure(VehicleInputs.from(turn.copy(enabled = false), key))
        assertEquals(listOf(KEY), events.accept(intArrayOf(2, 1, 2, 83, 5, 4, 0)))

        events.configure(VehicleInputs.from(VehicleInputs.Turn(83, 1, 2, 0), buttonPropId = 8))
        assertEquals(listOf(KEY), events.accept(intArrayOf(1, 5, 4, 0)))
    }
}
