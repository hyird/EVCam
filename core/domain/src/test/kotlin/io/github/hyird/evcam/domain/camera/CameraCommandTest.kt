package io.github.hyird.evcam.domain.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraCommandTest {
    @Test fun staleBootAndLegacySettingsCommandsAreRejected() {
        assertNull(CameraCommand.decode("camera.auto-record"))
        assertNull(CameraCommand.decode("camera.settings", "BLIND_SPOT"))
        assertNull(CameraCommand.decode("io.github.hyird.evcam.action.REFRESH_FISHEYE"))
        assertNull(CameraCommand.decode(null))
        assertEquals(CameraCommand.ToggleRecording, CameraCommand.decode(CameraCommand.ToggleRecording.action))
    }

    @Test fun malformedPreviewCommandsDoNotOpenAnotherCamera() {
        val fisheye = CameraCommand.ShowFisheye(0).action
        assertEquals(CameraCommand.ShowFisheye(3), CameraCommand.decode(fisheye, "3"))
        listOf(null, "", "left", "-1", "4", "99999999999").forEach { assertNull(CameraCommand.decode(fisheye, it)) }
        val blindSpot = CameraCommand.ShowBlindSpot(CameraCommand.Side.LEFT).action
        assertEquals(CameraCommand.ShowBlindSpot(CameraCommand.Side.RIGHT), CameraCommand.decode(blindSpot, "right"))
        listOf(null, "", "front").forEach { assertNull(CameraCommand.decode(blindSpot, it)) }
    }
}
