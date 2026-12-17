package io.github.hyird.evcam.ui.settings

import io.github.hyird.evcam.domain.camera.CameraCommand.Side
import io.github.hyird.evcam.domain.settings.RecordingCodec
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {
    @Test fun remappingDuringHalQueryDiscardsLateSizesAndUsesLatestRecordingEdits() = runTest {
        val custom = SettingsSnapshot.VehicleSelection(SettingsSnapshot.MODEL_CUSTOM)
        val snapshots = MutableStateFlow(SettingsSnapshot.All(vehicle = custom))
        val delayed = CompletableDeferred<Unit>()
        val choices = mutableListOf<String>()
        recordingOptions(snapshots, load = { vehicle ->
            val id = vehicle.mapping.front
            if (id == custom.customMapping.front) withContext(NonCancellable) { delayed.await() }
            id
        }) { recording, id -> "$id:${recording.codec}:${recording.segmentMinutes}" }
            .filterNotNull().onEach { choices.add(it) }.launchIn(backgroundScope)
        runCurrent()
        snapshots.value = snapshots.value.copy(vehicle = custom.copy(customMapping = custom.customMapping.copy(front = "6")))
        runCurrent()
        snapshots.value = snapshots.value.copy(recording = SettingsSnapshot.Recording(codec = RecordingCodec.HEVC, segmentMinutes = 3))
        delayed.complete(Unit)
        runCurrent()
        assertEquals(listOf("6:HEVC:3"), choices)
        snapshots.value = snapshots.value.copy(recording = snapshots.value.recording.copy(codec = RecordingCodec.AVC))
        runCurrent()
        assertEquals(listOf("6:HEVC:3", "6:AVC:3"), choices)
    }

    @Test fun leavingThePageRejectsOldResultsAndReopeningLoadsCurrentCapabilities() = runTest {
        val snapshots = MutableStateFlow(SettingsSnapshot.All())
        val delayed = CompletableDeferred<String>()
        var cameraSizes = delayed
        val rendered = mutableListOf<String>()
        val options = recordingOptions(snapshots, load = {
            withContext(NonCancellable) { cameraSizes.await() }
        }) { _, sizes -> sizes }.filterNotNull().onEach { rendered.add(it) }
        val first = options.launchIn(backgroundScope)
        runCurrent()
        first.cancel()
        cameraSizes = CompletableDeferred("1920×1080")
        options.launchIn(backgroundScope)
        runCurrent()
        delayed.complete("1280×720")
        runCurrent()
        assertEquals(listOf("1920×1080"), rendered)
    }

    @Test fun calibrationGesturesAfterImportUseNewIntrinsicsAndNeverCopyAcrossProfiles() {
        val initial = SettingsSnapshot.Fisheye().applyPreviewAvm960()
        val zoomed = LensGroup.PREVIEW.adjust(initial, 2, LensField.ZOOM, 1.75f)
        val edited = LensGroup.PREVIEW.adjust(zoomed, 2, LensField.K1, -0.32f)
        assertEquals(initial.paramsForIndex(2).copy(zoom = 1.75f, k1 = -0.32f), edited.paramsForIndex(2))
        val blindSpot = LensGroup.BLIND_SPOT.adjust(edited, 3, LensField.CENTER_Y, 0.6f)
        assertEquals(edited.params, blindSpot.params)
        assertEquals(initial.blindSpotParamsForIndex(2), blindSpot.blindSpotParamsForIndex(2))
        assertEquals(initial.blindSpotParamsForIndex(3).copy(centerY = 0.6f), blindSpot.blindSpotParamsForIndex(3))
        assertNull(LensGroup.PREVIEW.side(3))
        assertEquals(Side.LEFT, LensGroup.BLIND_SPOT.side(2))
        assertEquals(Side.RIGHT, LensGroup.BLIND_SPOT.side(3))
    }

    @Test fun displaySelectionAndDragDoNotRevertConcurrentGeometryOrTargetAnotherScreen() {
        val devices = listOf(DisplayChoice(4, 1280, 720), DisplayChoice(5, 800, 480))
        val unassigned = SettingsSnapshot.SecondaryDisplay(displayId = -1)
        val enabled = SecondaryDisplayState(unassigned, devices).toggle(unassigned, true)
        assertTrue(enabled.enabled)
        assertEquals(4, enabled.displayId)
        val rendered = SecondaryDisplayState(enabled, devices)
        val resized = enabled.copy(width = 680, x = 130, showBorder = true)
        assertEquals(resized.copy(height = 720), rendered.adjust(resized, DisplayField.HEIGHT, 2048))
        val other = resized.copy(displayId = 5)
        assertEquals(other, rendered.adjust(other, DisplayField.X, 550))
        assertEquals(other, SecondaryDisplayState(unassigned, devices).toggle(other, true))
    }
}
