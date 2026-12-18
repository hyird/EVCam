package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.domain.settings.RecordingCodec
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PipelineConfigTest {
    private val applied = SettingsSnapshot.All(
        vehicle = SettingsSnapshot.VehicleSelection(SettingsSnapshot.MODEL_CUSTOM),
        recording = SettingsSnapshot.Recording(1280, 720, 1, RecordingCodec.AVC),
    )
    private val remapped = applied.vehicle.copy(customMapping = applied.vehicle.customMapping.copy(front = "5", right = "6"))
    private val lenses = applied.fisheye.copy(enabled = true)
    private val usb = applied.storage.copy(location = "USB", customUsbPath = "/storage/ABCD-1234")

    private fun actions(next: SettingsSnapshot.All, resized: Boolean = false): Set<String> {
        val before = cameraSpecs(applied.vehicle.resolve().mapping)
        val after = cameraSpecs(next.vehicle.resolve().mapping)
        val plan = PipelinePlan(applied, next, before, after, rebuild = resized)
        return buildSet {
            if (plan.rebuild) add("rebuild")
            if (plan.restartRecording) add("restart")
            if (plan.nextSegment) add("duration")
            if (plan.storage) add("storage")
            if (plan.lenses) add("lenses")
            for (index in after.indices) if (plan.replaceInput(index)) add(after[index].name)
        }
    }

    @Test fun individualChangesLeaveUnrelatedResourcesRunning() {
        assertEquals(setOf("front", "right"), actions(applied.copy(vehicle = remapped)))
        assertEquals(setOf("lenses"), actions(applied.copy(fisheye = lenses)))
        assertEquals(setOf("storage"), actions(applied.copy(storage = usb)))
        assertEquals(setOf("storage"), actions(applied.copy(storage = applied.storage.copy(reservedGb = 0))))
        assertEquals(setOf("duration"), actions(applied.copy(recording = applied.recording.copy(segmentMinutes = 5))))
        assertEquals(setOf("restart"), actions(applied.copy(recording = applied.recording.copy(codec = RecordingCodec.HEVC))))
    }

    @Test fun restartAbsorbsDurationButKeepsTheNewRouteAndInputChanges() {
        val edits = applied.copy(
            vehicle = remapped, storage = usb, fisheye = lenses,
            recording = applied.recording.copy(segmentMinutes = 3),
        )
        assertEquals(setOf("duration", "storage", "front", "right", "lenses"), actions(edits))
        val codec = edits.copy(recording = edits.recording.copy(codec = RecordingCodec.HEVC))
        assertEquals(setOf("restart", "storage", "front", "right", "lenses"), actions(codec))
        // Automatic size selection after a remap can change the effective size in the same edit.
        assertEquals(setOf("rebuild"), actions(codec.copy(recording = codec.recording.copy(
            resolutionWidth = 0, resolutionHeight = 0,
        )), resized = true))
    }

    @Test fun sameEffectiveSizeAndEquivalentPresetsRequireNeitherRebuildNorReopen() {
        val auto = applied.recording.copy(resolutionWidth = 0, resolutionHeight = 0)
        assertEquals(emptySet<String>(), actions(applied.copy(recording = auto)))
        val a7 = SettingsSnapshot.VehicleSelection(SettingsSnapshot.MODEL_GALAXY_A7)
        val e5 = SettingsSnapshot.VehicleSelection(SettingsSnapshot.MODEL_GALAXY_E5)
        assertTrue(a7.sameCameraLayout(e5))
        assertTrue(a7.sameCameraLayout(a7.copy(customMapping = remapped.customMapping)))
        assertFalse(remapped.sameCameraLayout(applied.vehicle))
        val xinghan = SettingsSnapshot.VehicleSelection(SettingsSnapshot.MODEL_XINGHAN_7)
        val manual = applied.vehicle.copy(customMapping = xinghan.resolve().mapping)
        assertFalse(xinghan.sameCameraLayout(manual))
        val ids = arrayOf("0", "1", "2", "3")
        val before = cameraSpecs(manual.resolve().mappingFor(ids))
        val after = cameraSpecs(xinghan.resolve().mappingFor(ids))
        val plan = PipelinePlan(applied.copy(vehicle = manual), applied.copy(vehicle = xinghan), before, after, false)
        assertEquals(listOf("left"), after.indices.filter(plan::replaceInput).map { after[it].name })
    }

    @Test fun delayedResultIsInvalidatedByAnyPipelineInputButNotByServiceSettings() {
        assertFalse(applied.samePipelineSettings(applied.copy(fisheye = lenses)))
        assertFalse(applied.samePipelineSettings(applied.copy(storage = usb)))
        assertFalse(applied.samePipelineSettings(applied.copy(vehicle = remapped)))
        assertFalse(applied.samePipelineSettings(applied.copy(recording = applied.recording.copy(segmentMinutes = 10))))
        assertTrue(applied.samePipelineSettings(applied.copy(startup = applied.startup.copy(autoStartRecording = true))))
    }

    @Test fun editsDuringCameraLookupDoNotApplyStaleRemapOrRestartForRevertedCodec() = runTest {
        val mailbox = CameraMailbox()
        val opening = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val accepted = mutableListOf<Set<String>>()
        var latest = applied.copy(vehicle = remapped)
        fun submit(target: SettingsSnapshot.All) {
            latest = target
            mailbox.send("pipeline") {
                opening.complete(Unit)
                resume.await()
                if (target.samePipelineSettings(latest)) accepted.add(actions(target))
            }
        }
        submit(latest)
        val consumer = launch { repeat(2) { mailbox.receive(Long.MAX_VALUE) } }
        opening.await()
        repeat(1_000) { n ->
            submit(latest.copy(recording = applied.recording.copy(codec = if (n % 2 == 0) RecordingCodec.HEVC else RecordingCodec.AVC)))
        }
        submit(latest.copy(vehicle = applied.vehicle, storage = usb, fisheye = lenses))
        resume.complete(Unit)
        consumer.join()
        assertEquals(listOf(setOf("storage", "lenses")), accepted)
    }
}
