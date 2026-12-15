package io.github.hyird.evcam.media.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputMonitorTest {
    @Test fun openingDoesNotCountAsLiveAndOnlyFailureOfThatSlotTriggersReopen() {
        val front = InputMonitor()
        val back = InputMonitor()
        front.opened(100, 0)
        back.opened(100, 90)
        assertFalse(front.stalled(100 + InputMonitor.FIRST_FRAME_TIMEOUT_MS - 1, false, 0))
        assertEquals(0, front.rateHint(60))
        assertFalse(back.stalled(1_100, true, 120))
        assertTrue(front.stalled(100 + InputMonitor.FIRST_FRAME_TIMEOUT_MS, false, 0))
        front.failed(8_100)
        assertFalse(front.mayOpen(8_599))
        assertTrue(front.mayOpen(8_600))
        assertTrue(back.live)
        assertEquals(30, back.rateHint(60))
        assertTrue(back.stalled(4_100, false, 120))
    }

    @Test fun backoffIsBoundedAndFreshFramesResetIt() {
        val monitor = InputMonitor()
        repeat(10) { monitor.failed(it * 20_000L) }
        assertFalse(monitor.mayOpen(195_999))
        assertTrue(monitor.mayOpen(196_000))
        monitor.opened(196_000, 100)
        assertFalse(monitor.stalled(196_010, true, 101))
        assertEquals(60, monitor.rateHint(60))
        monitor.failed(196_100)
        assertFalse(monitor.live)
        assertTrue(monitor.mayOpen(196_600))
    }
}
