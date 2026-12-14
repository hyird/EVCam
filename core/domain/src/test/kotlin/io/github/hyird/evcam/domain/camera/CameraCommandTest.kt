package io.github.hyird.evcam.domain.camera

import io.github.hyird.evcam.domain.settings.SettingsCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraCommandTest {
    @Test fun staleBootRequestsCannotForceRecording() {
        assertNull(CameraCommand.decode("camera.auto-record"))
        assertEquals(CameraCommand.ToggleRecording, CameraCommand.decode(CameraCommand.ToggleRecording.action))
    }

    @Test fun settingsRequireAnExplicitKnownCategory() {
        val action = CameraCommand.SettingsChanged(SettingsCategory.AVOIDANCE).action
        assertEquals(CameraCommand.SettingsChanged(SettingsCategory.BLIND_SPOT), CameraCommand.decode(action, "BLIND_SPOT"))
        listOf(null, "", "all", "OTHER").forEach { assertNull(CameraCommand.decode(action, it)) }
        assertNull(CameraCommand.decode("io.github.hyird.evcam.action.REFRESH_FISHEYE"))
        assertNull(CameraCommand.decode(null))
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
