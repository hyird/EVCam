package io.github.hyird.evcam.platform.settings

import io.github.hyird.evcam.domain.camera.CAMERA_SLOT_COUNT
import io.github.hyird.evcam.domain.settings.AvoidanceBehaviors
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.domain.settings.FisheyeParams
import io.github.hyird.evcam.domain.settings.RecordingCodec
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Test

class PreferencesTest {
    @Test
    fun videoCodecHonorsSavedFormatAndDefaultsToAutoForUnknownValues() {
        assertEquals(RecordingCodec.AUTO, SettingsCodec.parseCodec(null))
        assertEquals(RecordingCodec.AUTO, SettingsCodec.parseCodec("unknown"))
        assertEquals(RecordingCodec.AVC, SettingsCodec.parseCodec("AVC"))
        assertEquals(RecordingCodec.HEVC, SettingsCodec.parseCodec("HEVC"))
    }

    @Test
    fun binaryCodecRoundTripsEverySectionAndRecoversGracefullyFromCorruption() {
        val custom = SettingsSnapshot.All(
            startup = SettingsSnapshot.Startup(
                autoStartOnBoot = false,
                autoStartRecording = true,
                autoOptimizeG2d = true,
            ),
            vehicle = SettingsSnapshot.VehicleSelection(
                modelId = SettingsSnapshot.MODEL_CUSTOM,
                customMapping = SettingsSnapshot.CameraMapping("3", "0", "2", "1"),
            ),
            recording = SettingsSnapshot.Recording(1920, 1080, 5, RecordingCodec.HEVC),
            storage = SettingsSnapshot.Storage("USB", "/mnt/usb0", "/mnt/custom", 12),
            customKey = SettingsSnapshot.CustomKey(enabled = false, buttonPropId = 123456),
            avoidance = SettingsSnapshot.Avoidance(
                behaviorMask = AvoidanceBehaviors.STOP_RECORDING or AvoidanceBehaviors.HIDE_BLIND_SPOT,
                targets = listOf("com.geely.avm_app.MainActivity"),
            ),
            blindSpot = SettingsSnapshot.BlindSpot(
                enabled = true,
                turnSignalPropId = 999888,
                correctionEnabled = true,
                windowMode = SettingsSnapshot.WINDOW_MODE_FLOATING_OVERLAY,
                hideDelaySeconds = 4,
                leftCorrection = BlindSpotCorrection(1.2f, 0.9f, -0.1f, 0.25f, 15f, mirrorH = true, mirrorV = false),
                rightCorrection = BlindSpotCorrection(0.8f, 1.1f, 0.3f, -0.2f, -30f, mirrorH = false, mirrorV = true),
                leftOverlay = SettingsSnapshot.BlindSpotOverlay(10, 20, 300, 400),
                rightOverlay = null,
                secondaryDisplay = SettingsSnapshot.SecondaryDisplay(true, 2, 180, 50, 60, 640, 480, true),
            ),
            fisheye = SettingsSnapshot.Fisheye(
                enabled = true,
                params = List(CAMERA_SLOT_COUNT) { calibration(0, it) },
                blindSpotEnabled = true,
                blindSpotParams = List(CAMERA_SLOT_COUNT) { calibration(1, it) },
            ),
            runtime = SettingsSnapshot.RuntimeFence(
                manualExitActive = true,
                manualExitBoot = 7,
                manualExitGeneration = 42L,
                tripBoot = 7,
                tripRecordingWanted = false,
            ),
        )

        val encoded = roundTrip(custom)
        assertEquals(custom, encoded)

        // Truncated or malformed headers fall back cleanly to defaults.
        assertEquals(SettingsSnapshot.All(), SettingsCodec.decode(ByteArrayInputStream(byteArrayOf(1, 2, 3))))

        // Version 1 binary payloads (before autoOptimizeG2d existed) migrate losslessly.
        val v2Bytes = ByteArrayOutputStream().also { SettingsCodec.encode(custom, it) }.toByteArray()
        val v1Bytes = ByteArrayOutputStream().apply {
            write(v2Bytes, 0, 4) // MAGIC
            write(byteArrayOf(0, 0, 0, 1)) // VERSION = 1
            write(v2Bytes, 8, 2) // autoStartOnBoot, autoStartRecording
            write(v2Bytes, 11, v2Bytes.size - 11) // skip autoOptimizeG2d byte at index 10
        }.toByteArray()
        val migrated = SettingsCodec.decode(ByteArrayInputStream(v1Bytes))
        assertEquals(custom.copy(startup = custom.startup.copy(autoOptimizeG2d = false)), migrated)
    }

    @Test
    fun resettingSingleLensOrWholeProfilePreservesTheOtherProfileAndSwitches() {
        var state = SettingsSnapshot.All(
            storage = SettingsSnapshot.Storage("USB", "/usb/detected", "/usb/custom", 5),
            customKey = SettingsSnapshot.CustomKey(enabled = false, buttonPropId = 777),
            blindSpot = SettingsSnapshot.BlindSpot(
                enabled = true,
                secondaryDisplay = SettingsSnapshot.SecondaryDisplay(enabled = false),
            ),
            fisheye = SettingsSnapshot.Fisheye(
                enabled = true,
                params = List(CAMERA_SLOT_COUNT) { calibration(0, it) },
                blindSpotEnabled = false,
                blindSpotParams = List(CAMERA_SLOT_COUNT) { calibration(1, it) },
            ),
        )

        // Single-lens reset only restores that camera slot in the targeted profile.
        val singleReset = state.fisheye.withPreviewParam(2, FisheyeParams.defaultForIndex(2))
        assertEquals(FisheyeParams.defaultForIndex(2), singleReset.paramsForIndex(2))
        assertEquals(calibration(0, 1), singleReset.paramsForIndex(1))
        assertEquals(calibration(1, 2), singleReset.blindSpotParamsForIndex(2))

        // Full preview profile reset preserves blind-spot profile, switches, and unrelated settings.
        state = roundTrip(state.copy(fisheye = state.fisheye.resetPreviewParams()))
        assertEquals(true, state.fisheye.enabled)
        assertEquals(false, state.fisheye.blindSpotEnabled)
        for (i in 0 until CAMERA_SLOT_COUNT) {
            assertEquals(FisheyeParams.defaultForIndex(i), state.fisheye.paramsForIndex(i))
            assertEquals(calibration(1, i), state.fisheye.blindSpotParamsForIndex(i))
        }
        assertEquals(true, state.blindSpot.enabled)
        assertEquals(false, state.customKey.enabled)
        assertEquals("/usb/custom", state.storage.customUsbPath)
    }

    @Test
    fun correctionResetDoesNotMoveWindowsOrResetTheSecondaryDisplay() {
        val leftOverlay = SettingsSnapshot.BlindSpotOverlay(120, 100, 400, 300)
        val rightOverlay = SettingsSnapshot.BlindSpotOverlay(750, 250, 500, 350)
        val secondary = SettingsSnapshot.SecondaryDisplay(enabled = true, displayId = 1, rotation = 90, x = 25)
        val edited = BlindSpotCorrection(1.1f, 1.2f, -0.2f, 0.2f, 40f, mirrorH = true, mirrorV = true)
        val initial = SettingsSnapshot.BlindSpot(
            correctionEnabled = true,
            leftCorrection = edited,
            rightCorrection = edited,
            leftOverlay = leftOverlay,
            rightOverlay = rightOverlay,
            secondaryDisplay = secondary,
        )

        val afterLeftReset = initial.resetCorrection("left")
        assertEquals(BlindSpotCorrection(), afterLeftReset.leftCorrection)
        assertEquals(40f, afterLeftReset.rightCorrection.rotation)
        assertEquals(leftOverlay, afterLeftReset.leftOverlay)

        val afterBothReset = afterLeftReset.resetCorrection("right")
        assertEquals(BlindSpotCorrection(), afterBothReset.rightCorrection)
        assertEquals(leftOverlay, afterBothReset.leftOverlay)
        assertEquals(rightOverlay, afterBothReset.rightOverlay)
        assertEquals(secondary, afterBothReset.secondaryDisplay)
        assertEquals(true, afterBothReset.correctionEnabled)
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

    private fun roundTrip(snapshot: SettingsSnapshot.All): SettingsSnapshot.All {
        val out = ByteArrayOutputStream()
        SettingsCodec.encode(snapshot, out)
        return SettingsCodec.decode(ByteArrayInputStream(out.toByteArray()))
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
