package io.github.hyird.evcam.service.avoidance

import android.content.Context
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.SettingsRepository

/** The main looper applies only the differences between the old and new active behaviors. */
internal class AvoidanceController(
    context: Context,
    private val targetDetector: ForegroundTargetDetector,
    private val isDisplayPowerOn: () -> Boolean,
    private val isUiVisible: () -> Boolean,
    private val onHideBlindSpot: () -> Unit,
    private val onHideFisheye: () -> Unit,
    private val onHideUi: () -> Unit,
    private val onRestoreUi: () -> Unit,
    private val onRecordingConditions: (SettingsSnapshot.Avoidance?) -> Unit,
    private val showToast: (String) -> Unit,
) {
    private var config = SettingsRepository.avoidanceConfig(context)
    private var active: SettingsSnapshot.Avoidance? = null
    private var restoreUi = false
    private var running = false
    private var awaitingFirstCheck = false
    var activeTarget: String? = null
        private set
    val isMainPreviewPaused: Boolean get() = active?.exitForeground == true
    fun shouldAvoidBlindSpotWindow(): Boolean = active?.hideBlindSpot == true

    fun start() {
        if (running || !isDisplayPowerOn()) return
        running = true
        // On wake don't briefly start the writer in an already active parking application.
        awaitingFirstCheck = config.enabled && config.stopRecording
        if (!awaitingFirstCheck) onRecordingConditions(null)
        if (config.enabled) targetDetector.start(config.targets, ::applyTarget)
    }

    fun updateConfig(next: SettingsSnapshot.Avoidance) {
        val previous = config
        if (next == previous) return
        config = next
        if (!running) return
        val target = activeTarget?.takeIf { it in next.targets && next.enabled }
        if (target != null || !next.enabled || !next.stopRecording) applyTarget(target)
        // Behavior-only changes use the current sample. Replacing targets needs a fresh first result.
        if (!next.enabled) targetDetector.cancel()
        else if (!previous.enabled || previous.targets != next.targets) targetDetector.start(next.targets, ::applyTarget)
    }

    fun stop() {
        running = false
        targetDetector.cancel()
        awaitingFirstCheck = false
        restoreUi = false
        active = null
        activeTarget = null
    }

    private fun applyTarget(target: String?) {
        val previous = active
        val next = if (target != null) config else null
        if (!awaitingFirstCheck && previous == next && target == activeTarget) return
        awaitingFirstCheck = false
        active = next
        activeTarget = target
        AppLog.i(TAG, "avoidance target=$target behaviors=${next?.behaviorLabels()}")
        onRecordingConditions(next)
        if (next?.hideBlindSpot == true && previous?.hideBlindSpot != true) onHideBlindSpot()
        if (next?.exitForeground == true && previous?.exitForeground != true) {
            restoreUi = isUiVisible()
            if (restoreUi) onHideUi()
        } else if (next?.exitForeground != true && restoreUi) {
            restoreUi = false
            onRestoreUi()
        }
        if (previous == null && next != null) {
            onHideFisheye()
            showToast("避让中")
        } else if (previous != null && next == null) {
            showToast("避让结束")
        }
    }

    private companion object {
        const val TAG = "CameraService"
    }
}
