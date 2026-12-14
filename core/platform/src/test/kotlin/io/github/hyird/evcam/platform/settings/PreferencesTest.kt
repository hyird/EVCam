package io.github.hyird.evcam.platform.settings

import io.github.hyird.evcam.domain.settings.FisheyeParams
import io.github.hyird.evcam.domain.settings.RecordingCodec
import io.github.hyird.evcam.platform.settings.Preferences.BlindSpot
import io.github.hyird.evcam.platform.settings.Preferences.SecondaryDisplay
import io.github.hyird.evcam.platform.settings.Preferences.Storage
import org.junit.Assert.assertEquals
import org.junit.Test

class PreferencesTest {
    @Test
    fun videoCodecHonorsSavedFormatAndDefaultsToAutoForExistingInstallations() {
        assertEquals(RecordingCodec.AUTO, Preferences.Recording.codec(null))
        assertEquals(RecordingCodec.AUTO, Preferences.Recording.codec("unknown"))
        assertEquals(RecordingCodec.AVC, Preferences.Recording.codec("AVC"))
        assertEquals(RecordingCodec.HEVC, Preferences.Recording.codec("HEVC"))
    }

    @Test
    fun resettingEitherLensProfilePreservesTheOtherProfileAndSwitches() {
        val profiles = listOf(Preferences.Fisheye.preview, Preferences.Fisheye.blindSpot)
        for (reset in profiles) {
            val values = mutableMapOf<String, Any>()
            values[BlindSpot.ENABLED] = true
            values[SecondaryDisplay.ENABLED] = false
            values[Preferences.CustomKey.ENABLED] = false
            values[Storage.LOCATION] = "USB"
            values[Storage.CUSTOM_USB_PATH] = "/usb/custom"
            values[Storage.DETECTED_USB_PATH] = "/usb/detected"
            profiles.forEachIndexed { p, profile ->
                values[profile.enabled] = p == 0
                profile.cameras.forEachIndexed { index, camera ->
                    camera.write(calibration(p, index)) { key, value -> values[key] = value }
                }
            }

            reset.resetParams { values.remove(it) }

            profiles.forEachIndexed { p, profile ->
                assertEquals(p == 0, values[profile.enabled])
                profile.cameras.forEachIndexed { index, camera ->
                    val defaults = if (p == 0) FisheyeParams.defaultForIndex(index) else FisheyeParams.avm960ForIndex(index)
                    val actual = camera.read { key, default -> values[key] as Float? ?: default }
                    val expected = if (profile == reset) defaults else calibration(p, index)
                    assertEquals(expected, actual)
                }
            }
            assertEquals(true, values[BlindSpot.ENABLED])
            assertEquals(false, values[SecondaryDisplay.ENABLED])
            assertEquals(false, values[Preferences.CustomKey.ENABLED])
            assertEquals("USB", values[Storage.LOCATION])
            assertEquals("/usb/custom", values[Storage.CUSTOM_USB_PATH])
            assertEquals("/usb/detected", values[Storage.DETECTED_USB_PATH])
        }
    }

    @Test
    fun correctionResetDoesNotMoveWindowsOrResetTheSecondaryDisplay() {
        val left = BlindSpot.side("left")
        val right = BlindSpot.side("right")
        val windows = mapOf<String, Any>(
            left.x to 120, right.x to 750, left.y to 100, right.y to 250,
            left.width to 400, right.width to 500, left.height to 300, right.height to 350,
            SecondaryDisplay.X to 25, SecondaryDisplay.ROTATION to 90, BlindSpot.CORRECTION_ENABLED to true,
        )
        val values = windows.toMutableMap()
        for (side in listOf(left, right)) {
            values[side.scaleX] = 1.1f
            values[side.scaleY] = 1.2f
            values[side.translateX] = -0.2f
            values[side.translateY] = 0.2f
            values[side.rotation] = 40f
            values[side.mirrorH] = true
            values[side.mirrorV] = true
        }

        left.resetCorrection { values.remove(it) }
        assertEquals(40f, values[right.rotation])
        right.resetCorrection { values.remove(it) }

        assertEquals(windows, values)
    }

    @Test
    fun onlyTheFourCameraVariantSubstitutesAnUnavailableLeftCamera() {
        val model = VehicleModelSettings.models.single { it.detectFourCameraLayout }
        val expected = model.mapping
        val fourCameras = arrayOf("0", "1", "2", "3")
        assertEquals(expected.copy(left = "0"), model.mappingFor(fourCameras))
        assertEquals(expected, model.mappingFor(arrayOf("0", "1", "2", expected.left)))
        assertEquals(expected, model.mappingFor(arrayOf("0", "1", "2")))
        assertEquals(expected, model.mappingFor(arrayOf("0", "1", "2", "3", "5")))
        assertEquals(expected, model.copy(detectFourCameraLayout = false).mappingFor(fourCameras))
    }

    private fun calibration(profile: Int, camera: Int): FisheyeParams {
        val offset = profile * 10f + camera
        return FisheyeParams.defaultForIndex(camera).copy(
            k1 = offset + 0.1f, k2 = offset + 0.2f, k3 = offset + 0.3f, k4 = offset + 0.4f,
            zoom = offset + 1.7f, centerX = offset + 0.45f, centerY = offset + 0.55f,
            fx = offset + 480f, fy = offset + 460f, sourceWidth = offset + 960f, sourceHeight = offset + 720f,
        )
    }
}
