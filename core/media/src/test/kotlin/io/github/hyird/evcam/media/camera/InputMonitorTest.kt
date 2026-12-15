package io.github.hyird.evcam.media.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InputMonitorTest {
    @Test fun openingDoesNotCountAsLiveAndOnlyFailureOfThatSlotTriggersReopen() {
        val front = InputMonitor()
        val back = InputMonitor()
        front.opened(100, 0)
        back.opened(100, 90)
        assertNull(front.observe(100 + InputMonitor.FIRST_FRAME_TIMEOUT_MS - 1, false, 0))
        assertEquals(0, front.rateHint(60))
        assertNull(back.observe(1_100, true, 120))
        assertEquals(InputChange.FirstFrameTimeout, front.observe(100 + InputMonitor.FIRST_FRAME_TIMEOUT_MS, false, 0))
        assertFalse(front.mayOpen(8_599))
        assertTrue(front.mayOpen(8_600))
        assertTrue(back.live)
        assertEquals(30, back.rateHint(60))
        assertEquals(InputChange.Expired, back.observe(4_100, false, 120))
        assertFalse(back.live)
        assertEquals(0, back.rateHint(60))
        assertNull(back.observe(4_349, false, 120))
        assertEquals(InputChange.Reconnect, back.observe(4_350, false, 120))
        assertFalse(back.mayOpen(4_599))
        assertTrue(back.mayOpen(4_600))
    }

    @Test fun backoffIsBoundedAndFreshFramesResetIt() {
        val monitor = InputMonitor()
        repeat(10) { monitor.failed(it * 20_000L) }
        assertFalse(monitor.mayOpen(195_999))
        assertTrue(monitor.mayOpen(196_000))
        monitor.opened(196_000, 100)
        assertEquals(InputChange.Recovered(10, 196_010, null), monitor.observe(196_010, true, 101))
        assertEquals(60, monitor.rateHint(60))
        monitor.failed(196_100)
        assertFalse(monitor.live)
        assertTrue(monitor.mayOpen(196_600))
    }

    @Test fun delayedPollCannotTurnAnAlreadyExpiredLatchIntoARecovery() {
        val input = InputMonitor()
        input.opened(0, 100)
        input.observe(250, true, 104)
        input.observe(500, true, 104)
        assertEquals(250L, input.lastFrameSeenAt)
        assertEquals(InputChange.Expired, input.observe(5_000, false, 130))
        assertNull(input.observe(5_010, true, 130))
        assertFalse(input.live)
        assertEquals(InputChange.Recovered(0, 250, 5_000), input.observe(5_250, true, 131))
        assertTrue(input.live)
        assertFalse(input.confirming)
        assertNull(input.observe(6_250, true, 161))
        assertEquals(30, input.rateHint(60))
    }

    @Test fun reconnectRequiresANewFrameAndMeasuresThroughFailedOpensAndWarmup() {
        val input = InputMonitor()
        input.opened(0, 0)
        input.observe(100, true, 1)
        input.observe(3_100, false, 1)
        assertEquals(InputChange.Reconnect, input.observe(3_350, false, 1))
        input.failed(3_600)
        assertFalse(input.mayOpen(4_599))
        input.opened(4_600, 1)
        assertNull(input.observe(4_700, true, 1))
        assertFalse(input.live)
        assertEquals(InputChange.FirstFrameTimeout, input.observe(12_600, false, 1))
        assertFalse(input.mayOpen(14_599))
        input.opened(14_600, 1)
        assertEquals(InputChange.Recovered(3, 11_750, 14_750), input.observe(14_850, true, 2))
        assertTrue(input.live)
        assertNull(input.observe(15_100, true, 3))
    }

    @Test fun staggeredFourInputLossDefersOnlyTheUnconfirmedLastInputDrain() {
        val inputs = List(4) { InputMonitor().apply { opened(0, 0); observe(100, true, 1) } }
        val batch = InputBatch()
        fun poll(now: Long, onlineMask: Int) {
            batch.reset()
            inputs.forEachIndexed { index, input ->
                if (input.live || input.confirming) input.observe(now, onlineMask and (1 shl index) != 0, 1)
                batch.include(index, input, now)
            }
        }
        poll(3_100, 0b1011)
        poll(3_353, 0b0010)
        assertEquals(0b0010, batch.liveMask)
        assertFalse(batch.deferDrain(active = true))
        poll(3_605, 0)
        assertEquals(0b1111, batch.recentExpiredMask)
        assertEquals(0b0010, batch.confirmingMask)
        assertTrue(batch.deferDrain(active = true))
        assertFalse(batch.deferDrain(active = false))
        poll(3_855, 0)
        assertFalse(batch.deferDrain(active = true))
        poll(4_101, 0)
        assertEquals(0b1011, batch.recentExpiredMask)
    }
}
