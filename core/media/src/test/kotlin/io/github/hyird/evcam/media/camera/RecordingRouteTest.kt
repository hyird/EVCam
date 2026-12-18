package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.platform.storage.StoragePathHelper.RecordingTarget
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation.*
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingRouteTest {
    private val safety = RecordingSafety()
    private val internal = RecordingTarget(INTERNAL, File("/data/recordings"))
    private val usb = RecordingTarget(USB, File("/storage/USB1/Android/data/app/recordings"))

    @Test fun ejectOnlyInterruptsTheAffectedWriterAndMountClearsBackoff() {
        val route = RecordingRoute(USB, safety)
        assertFalse(route.eject("/storage/USB", usb, usb, 1))
        assertEquals(USB, route.target(2))
        assertTrue(route.eject("/storage/USB1/", usb, internal, 100))
        assertEquals(INTERNAL, route.target(101))
        route.refresh(USB)
        assertEquals(USB, route.target(102))
    }

    @Test fun publishFailureSurvivesSettingsRefreshAndDefersSameDriveBeyondNextSegment() {
        val route = RecordingRoute(USB, safety)
        route.publicationFailed(usb, 100)
        assertEquals(INTERNAL, route.target(300_100))
        route.refresh(USB)
        assertEquals(setOf(usb.directory), safety.excludedDirectories(300_101))
        val other = RecordingTarget(USB, File("/storage/USB2/Android/data/app/recordings"))
        assertFalse(safety.publicationVerified(other))
        assertEquals(setOf(usb.directory), safety.excludedDirectories(599_999))
        assertTrue(safety.excludedDirectories(600_100).isEmpty())
        assertEquals(USB, route.target(600_100))
        assertTrue(safety.publicationVerified(usb))
        assertFalse(safety.publicationVerified(usb))
    }

    @Test fun delayedPublishFailureExcludesOnlyThePreviousDrive() {
        val route = RecordingRoute(USB, safety)
        route.publicationFailed(usb, 100, blockUsb = false)
        assertEquals(USB, route.target(101))
        assertEquals(setOf(usb.directory), safety.excludedDirectories(101))
        assertTrue(safety.excludedDirectories(600_100).isEmpty())
    }

    @Test fun repeatedProbeFailureRenewsCooldownWithoutBlockingNonUsbDestinations() {
        val route = RecordingRoute(USB, safety)
        route.publicationFailed(usb, 0)
        assertEquals(USB, route.target(600_000))
        route.publicationFailed(usb, 600_001)
        assertEquals(INTERNAL, route.target(900_000))
        route.refresh(PUBLIC_DCIM)
        assertEquals(PUBLIC_DCIM, route.target(900_001))
        route.refresh(USB)
        assertEquals(setOf(usb.directory), safety.excludedDirectories(900_002))
    }

    @Test fun ejectCancelsPendingSwitchWithoutInterruptingTheInternalSegment() {
        val route = RecordingRoute(USB, safety)
        assertFalse(route.eject("/storage/USB1", internal, usb, 500))
        assertEquals(INTERNAL, route.target(30_499))
        assertEquals(USB, route.target(30_500))
        route.refresh(PUBLIC_DCIM)
        route.usbFailed(31_000)
        assertEquals(PUBLIC_DCIM, route.target(31_001))
    }
}
