package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.platform.storage.StoragePathHelper.RecordingTarget
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation.*
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingRouteTest {
    private val internal = RecordingTarget(INTERNAL, File("/data/recordings"))
    private val usb = RecordingTarget(USB, File("/storage/USB1/Android/data/app/recordings"))

    @Test fun ejectOnlyInterruptsTheAffectedWriterAndMountClearsBackoff() {
        val route = RecordingRoute(USB)
        assertFalse(route.eject("/storage/USB", usb, usb, 1))
        assertEquals(USB, route.target(2))
        assertTrue(route.eject("/storage/USB1/", usb, internal, 100))
        assertEquals(INTERNAL, route.target(101))
        route.refresh(USB)
        assertEquals(USB, route.target(102))
    }

    @Test fun ejectCancelsPendingSwitchWithoutInterruptingTheInternalSegment() {
        val route = RecordingRoute(USB)
        assertFalse(route.eject("/storage/USB1", internal, usb, 500))
        assertEquals(INTERNAL, route.target(30_499))
        assertEquals(USB, route.target(30_500))
        route.refresh(PUBLIC_DCIM)
        route.usbFailed(31_000)
        assertEquals(PUBLIC_DCIM, route.target(31_001))
    }
}
