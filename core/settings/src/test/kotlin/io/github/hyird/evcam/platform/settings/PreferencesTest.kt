package io.github.hyird.evcam.platform.settings

import io.github.hyird.evcam.domain.camera.CAMERA_SLOT_COUNT
import io.github.hyird.evcam.domain.settings.AvoidanceBehaviors
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.domain.settings.FisheyeParams
import io.github.hyird.evcam.domain.settings.RecordingCodec
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
    fun binaryCodecRoundTripsEverySectionAndDetectsSilentCorruption() {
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

        val record = SettingsRecord(87, custom)
        val bytes = encode(record)
        assertEquals(SettingsLoad.Loaded(record), SettingsCodec.load { bytes.inputStream() })

        // A bit flip between two valid boot policies must not silently enable startup.
        bytes[16] = 1
        assertTrue(failure(bytes) is SettingsFailure.Corrupt)
    }

    @Test
    fun legacyVersionsRetainCameraSettingsAndManualFencesWhenResaved() {
        for (version in 1..2) {
            val legacy = SettingsCodec.load { legacySettings(version).inputStream() } as SettingsLoad.Loaded
            val migrated = roundTrip(legacy.record.snapshot)
            assertEquals(SettingsSnapshot.Startup(false, true, version == 2), migrated.startup)
            assertEquals(SettingsSnapshot.CameraMapping("3", "0", "2", "1"), migrated.vehicle.resolve().mapping)
            assertEquals(SettingsSnapshot.Recording(1920, 1080, 5, RecordingCodec.HEVC), migrated.recording)
            assertEquals(SettingsSnapshot.Storage("USB", "/mnt/usb0", null, 12), migrated.storage)
            assertEquals(SettingsSnapshot.RuntimeFence(true, 7, 42L, 7, false), migrated.runtime)
        }
    }

    @Test
    fun missingUnsupportedCorruptAndUnreadableAreDistinct() {
        assertEquals(SettingsLoad.Missing, SettingsCodec.load { null })
        val futureHeader = byteArrayOf(0x45, 0x56, 0x53, 0x32, 0, 0, 0, 77)
        assertTrue(failure(futureHeader) is SettingsFailure.NewerVersion)
        assertTrue(failure(byteArrayOf(1, 2, 3)) is SettingsFailure.Corrupt)
        val v2 = legacySettings(2)
        assertTrue(failure(v2.copyOf(v2.lastIndex)) is SettingsFailure.Corrupt)
        assertTrue(failure(v2 + 0.toByte()) is SettingsFailure.Corrupt)
        v2[v2.lastIndex] = 2
        assertTrue(failure(v2) is SettingsFailure.Corrupt)
        val unreadable = SettingsCodec.load { throw IOException("unavailable") } as SettingsLoad.Protected
        assertTrue(unreadable.failure is SettingsFailure.Read)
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
        val singleReset = state.fisheye.resetPreviewParam(2)
        assertEquals(FisheyeParams.defaultForIndex(2), singleReset.paramsForIndex(2))
        assertEquals(calibration(0, 1), singleReset.paramsForIndex(1))
        assertEquals(calibration(1, 2), singleReset.blindSpotParamsForIndex(2))
        val blindSpotReset = state.fisheye.resetBlindSpotParam(1)
        assertEquals(FisheyeParams.avm960ForIndex(1), blindSpotReset.blindSpotParamsForIndex(1))
        assertEquals(calibration(1, 2), blindSpotReset.blindSpotParamsForIndex(2))
        assertEquals(calibration(0, 1), blindSpotReset.paramsForIndex(1))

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
        val model = SettingsSnapshot.vehicleModels.single { it.detectFourCameraLayout }
        val expected = model.mapping
        val fourCameras = arrayOf("0", "1", "2", "3")
        assertEquals(expected.copy(left = "0"), model.mappingFor(fourCameras))
        assertEquals(expected, model.mappingFor(arrayOf("0", "1", "2", expected.left)))
        assertEquals(expected, model.mappingFor(arrayOf("0", "1", "2")))
        assertEquals(expected, model.mappingFor(arrayOf("0", "1", "2", "3", "5")))
        assertEquals(expected, model.copy(detectFourCameraLayout = false).mappingFor(fourCameras))
    }

    private fun roundTrip(snapshot: SettingsSnapshot.All): SettingsSnapshot.All {
        val bytes = encode(SettingsRecord(1, snapshot))
        return (SettingsCodec.load { bytes.inputStream() } as SettingsLoad.Loaded).record.snapshot
    }

    private fun encode(record: SettingsRecord): ByteArray =
        ByteArrayOutputStream().also { SettingsCodec.encode(record, it) }.toByteArray()

    private fun failure(bytes: ByteArray) =
        (SettingsCodec.load { bytes.inputStream() } as SettingsLoad.Protected).failure

    // Frozen legacy layout, independent of the current encoder and its checksummed header.
    private fun legacySettings(version: Int): ByteArray = ByteArrayOutputStream().also { bytes ->
        with(DataOutputStream(bytes)) {
            writeInt(0x45565332)
            writeInt(version)
            writeBoolean(false)
            writeBoolean(true)
            if (version == 2) writeBoolean(true)
            listOf("custom", "3", "0", "2", "1").forEach(::writeUTF)
            writeInt(1920)
            writeInt(1080)
            writeInt(5)
            writeUTF("HEVC")
            writeUTF("USB")
            writeBoolean(true)
            writeUTF("/mnt/usb0")
            writeBoolean(false)
            writeInt(12)
            writeBoolean(false)
            writeInt(123456)
            writeInt(0)
            writeInt(0)
            writeBoolean(true)
            writeInt(999888)
            writeBoolean(true)
            writeUTF("floating_overlay")
            listOf(1, 2, 0, 4).forEach(::writeInt)
            repeat(2) {
                listOf(1f, 1f, 0f, 0f, 0f).forEach(::writeFloat)
                writeBoolean(false)
                writeBoolean(false)
            }
            writeBoolean(false)
            writeBoolean(false)
            writeBoolean(true)
            listOf(2, 180, 50, 60, 640, 480).forEach(::writeInt)
            writeBoolean(true)
            repeat(2) {
                writeBoolean(true)
                repeat(4 * 11) { writeFloat(1f) }
            }
            writeBoolean(true)
            writeInt(7)
            writeLong(42)
            writeInt(7)
            writeByte(0)
        }
    }.toByteArray()

    private fun calibration(profile: Int, camera: Int): FisheyeParams {
        val offset = profile * 10f + camera
        return FisheyeParams.defaultForIndex(camera).copy(
            k1 = offset + 0.1f, k2 = offset + 0.2f, k3 = offset + 0.3f, k4 = offset + 0.4f,
            zoom = offset + 1.7f, centerX = offset + 0.45f, centerY = offset + 0.55f,
            fx = offset + 480f, fy = offset + 460f, sourceWidth = offset + 960f, sourceHeight = offset + 720f,
        )
    }
}
