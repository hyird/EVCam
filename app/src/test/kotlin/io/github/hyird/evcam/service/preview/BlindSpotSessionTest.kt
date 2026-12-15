package io.github.hyird.evcam.service.preview

import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BlindSpotSessionTest {
    @After
    fun tearDown() {
        BlindSpotSessionStore.publish(null)
    }

    @Test
    fun cancellationBeforeActivityLaunchCompletesLeavesNullStateForImmediateFinish() {
        val initial = BlindSpotSession(
            sessionId = 1L,
            side = "left",
            cameraIndex = 2,
            correction = BlindSpotCorrection(scaleX = 1.2f, mirrorH = true),
        )
        BlindSpotSessionStore.publish(initial)
        assertEquals(initial, BlindSpotSessionStore.flow.value)

        // Turn signal turns off or parking avoidance preempts before AMS finishes onCreate().
        BlindSpotSessionStore.publish(null)
        assertNull(BlindSpotSessionStore.flow.value)
    }

    @Test
    fun newerSessionSupersedesPendingLaunchAndLiveCorrectionUpdatesInPlace() {
        val left = BlindSpotSession(1L, "left", 2, BlindSpotCorrection())
        val right = BlindSpotSession(2L, "right", 3, BlindSpotCorrection(mirrorH = true))
        BlindSpotSessionStore.publish(left)
        BlindSpotSessionStore.publish(right)
        assertEquals(2L, BlindSpotSessionStore.flow.value?.sessionId)
        assertEquals("right", BlindSpotSessionStore.flow.value?.side)

        val updatedRight = right.copy(correction = BlindSpotCorrection(rotation = 15f, mirrorH = true))
        BlindSpotSessionStore.publish(updatedRight)
        assertEquals(15f, BlindSpotSessionStore.flow.value?.correction?.rotation)
    }
}
