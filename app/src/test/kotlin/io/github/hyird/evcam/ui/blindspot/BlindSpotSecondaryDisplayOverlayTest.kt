package io.github.hyird.evcam.ui.blindspot

import org.junit.Assert.assertEquals
import org.junit.Test

class BlindSpotSecondaryDisplayOverlayTest {
    @Test
    fun rotatedDisplayMirrorsTheWholeWindowAsItResizes() {
        assertEquals(680, secondaryOffset(offset = 120, displaySize = 1200, windowSize = 400, rotation = 180))
        assertEquals(480, secondaryOffset(offset = 120, displaySize = 1200, windowSize = 600, rotation = 180))
        assertEquals(120, secondaryOffset(offset = 120, displaySize = 1200, windowSize = 600, rotation = 90))
    }

    @Test
    fun savedPlacementFromAWiderDisplayStaysVisibleAtEitherEdge() {
        assertEquals(240, secondaryOffset(offset = 900, displaySize = 640, windowSize = 400, rotation = 0))
        assertEquals(0, secondaryOffset(offset = 900, displaySize = 640, windowSize = 400, rotation = 180))
        assertEquals(0, secondaryOffset(offset = 900, displaySize = 640, windowSize = 640, rotation = 270))
    }
}
