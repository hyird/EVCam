package io.github.hyird.evcam.service

import android.content.Context
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.media.camera.CameraEngine
import io.github.hyird.evcam.platform.settings.SettingsRepository
import io.github.hyird.evcam.service.avoidance.AvoidanceController
import io.github.hyird.evcam.service.keepalive.KeepAliveOrchestrator
import io.github.hyird.evcam.service.preview.BlindSpotController
import io.github.hyird.evcam.vehicle.VehicleSignals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Observes the in-memory [SettingsRepository.flow] directly without disk round-trips or broadcast categories. */
internal class SettingsRuntimeCoordinator(
    private val context: Context,
    private val engine: CameraEngine,
    private val blindSpot: BlindSpotController,
    private val signals: VehicleSignals,
    private val avoidance: AvoidanceController,
    private val keepAlive: KeepAliveOrchestrator,
    private val onAutoOptimizeG2dEnabled: () -> Unit = {},
    private val onAutoRecordingChanged: (Boolean) -> Unit,
) {
    private var applied: SettingsSnapshot.All = SettingsRepository.snapshot(context)
    private var collector: Job? = null

    fun start(scope: CoroutineScope) {
        applied = SettingsRepository.snapshot(context)
        signals.configure(applied.blindSpot, applied.customKey)
        collector?.cancel()
        collector = scope.launch {
            SettingsRepository.flow(context).collect { next ->
                applyDiff(applied, next)
                applied = next
            }
        }
    }

    fun stop() {
        collector?.cancel()
        collector = null
    }

    private fun applyDiff(old: SettingsSnapshot.All, next: SettingsSnapshot.All) {
        if (old === next) return
        if (old.startup != next.startup) {
            onAutoRecordingChanged(next.startup.autoStartRecording)
            keepAlive.refresh()
            if (!old.startup.autoOptimizeG2d && next.startup.autoOptimizeG2d) {
                onAutoOptimizeG2dEnabled()
            }
        }
        if (old.vehicle != next.vehicle) {
            engine.reloadCameras()
            if (!next.recording.hasExplicitResolution) engine.reloadRecording()
        }
        if (old.recording != next.recording) {
            engine.reloadRecording()
        }
        if (old.storage != next.storage) {
            engine.reloadStorage()
        }
        if (old.fisheye != next.fisheye) {
            engine.applyFisheyeSettings(next.fisheye)
        }
        if (old.avoidance != next.avoidance) {
            avoidance.updateConfig(next.avoidance)
        }
        if (old.blindSpot != next.blindSpot) {
            blindSpot.updateConfig(next.blindSpot)
        }
        if (signalInputsChanged(old, next)) {
            signals.configure(next.blindSpot, next.customKey)
        }
    }

    private fun signalInputsChanged(old: SettingsSnapshot.All, next: SettingsSnapshot.All): Boolean {
        if (old.customKey != next.customKey) return true
        val a = old.blindSpot
        val b = next.blindSpot
        return a.enabled != b.enabled ||
            a.turnSignalPropId != b.turnSignalPropId ||
            a.leftValue != b.leftValue ||
            a.rightValue != b.rightValue ||
            a.offValue != b.offValue
    }
}
