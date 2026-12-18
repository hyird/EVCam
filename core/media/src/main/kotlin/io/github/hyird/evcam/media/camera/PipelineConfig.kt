package io.github.hyird.evcam.media.camera

import android.hardware.camera2.CameraManager
import io.github.hyird.evcam.domain.camera.CameraSpec
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.media.jni.NativeCompositor
import io.github.hyird.evcam.platform.settings.RecordingConfig
import io.github.hyird.evcam.platform.settings.RecordingSettings

/** A single settings revision, including the effective layout and resolution chosen for it. */
internal class PipelineConfig private constructor(
    private val snapshot: SettingsSnapshot.All,
    private val cameras: CameraLayout,
    val recording: RecordingConfig,
) {
    val specs get() = cameras.specs
    val fisheye get() = snapshot.fisheye
    val storage get() = snapshot.storage

    fun matches(latest: SettingsSnapshot.All) = snapshot.samePipelineSettings(latest)

    fun slot(index: Int, native: NativeCompositor, wake: () -> Unit): CameraSlot {
        val spec = specs[index]
        return CameraSlot(index, spec, native, cameras.sources.getValue(spec.cameraId), wake)
    }

    fun planFrom(previous: PipelineConfig) = PipelinePlan(
        previous.snapshot, snapshot, previous.specs, specs, rebuild = previous.recording.size != recording.size,
    )

    companion object {
        suspend fun resolve(
            manager: CameraManager,
            snapshot: SettingsSnapshot.All,
            previous: PipelineConfig? = null,
        ): PipelineConfig {
            if (previous != null && previous.matches(snapshot)) return previous
            val old = previous?.cameras
            val automatic = !snapshot.recording.hasExplicitResolution
            val cameras = if (previous != null && old != null && (!automatic || old.supportedSizes != null) &&
                snapshot.vehicle.sameCameraLayout(previous.snapshot.vehicle)
            ) old else CameraDeviceCapabilities.layout(manager, snapshot.vehicle.resolve(), automatic, old)
            val recording = if (previous != null && cameras === old && snapshot.recording == previous.snapshot.recording) {
                previous.recording
            } else RecordingSettings.resolveConfig(snapshot.recording, cameras.supportedSizes.orEmpty())
            return PipelineConfig(snapshot, cameras, recording)
        }
    }
}

/** After a suspended HAL lookup, unrelated service edits do not invalidate its result. */
internal fun SettingsSnapshot.All.samePipelineSettings(other: SettingsSnapshot.All): Boolean =
    this === other || recording == other.recording && vehicle == other.vehicle &&
        fisheye == other.fisheye && storage == other.storage

internal fun SettingsSnapshot.VehicleSelection.sameCameraLayout(other: SettingsSnapshot.VehicleSelection): Boolean {
    if (this == other) return true
    val a = resolve()
    val b = other.resolve()
    return a.mapping == b.mapping && a.detectFourCameraLayout == b.detectFourCameraLayout
}

/** Compare the last applied state directly to the resolved target, never to an intervening request.
 * Rebuilding consumes every edit. Restarting a writer consumes a duration change, but the new
 * route still has to be applied to the surviving controller before the next start. */
internal class PipelinePlan(
    previous: SettingsSnapshot.All,
    next: SettingsSnapshot.All,
    private val before: List<CameraSpec>,
    private val after: List<CameraSpec>,
    val rebuild: Boolean,
) {
    val restartRecording = !rebuild && previous.recording.codec != next.recording.codec
    val nextSegment = !rebuild && !restartRecording && previous.recording.segmentMinutes != next.recording.segmentMinutes
    val lenses = !rebuild && previous.fisheye != next.fisheye
    val storage = !rebuild && previous.storage != next.storage

    fun replaceInput(index: Int): Boolean = !rebuild && before[index] != after[index]
}
