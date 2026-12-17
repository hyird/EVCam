package io.github.hyird.evcam.media.camera

import org.junit.Assert.*
import org.junit.Test

class OutputBindingTest {
    @Test fun rejectedReplacementCannotInheritThePreviousFrameOrLoseTheNewRequest() {
        val old = Any()
        val next = Any()
        var reject = true
        var window: Any? = null
        val output = OutputBinding<Any>(1) { target ->
            if (target === next && reject) false else { window = target; true }
        }
        output.request(old)
        output.bind(true)
        output.observe(2, 2, 0)
        assertSame(old, output.presented)
        output.request(next)
        assertNull(window)
        assertNull(output.presented)
        reject = false
        output.observe(2, 2, 100)
        assertSame(next, window)
        assertNull(output.presented)
        output.observe(2, 2, 200)
        assertSame(next, output.presented)
        output.observe(0, 0, 300)
        assertNull(output.presented)
        assertFalse(output.bound)
        output.observe(0, 0, 1200)
        assertTrue(output.bound)
        output.bind(false)
        assertNull(output.presented)
        output.request(null)
        output.bind(true)
        assertFalse(output.bound)
    }
}
