package io.github.hyird.evcam.service

import android.os.PowerManager
import android.util.Size
import android.view.Surface
import io.github.hyird.evcam.domain.camera.CameraCommand
import io.github.hyird.evcam.domain.camera.RecordingIntentPolicy
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.media.camera.CameraEngine
import io.github.hyird.evcam.permissions.AdbPermissionHelper
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.SettingsRepository
import io.github.hyird.evcam.service.avoidance.AvoidanceController
import io.github.hyird.evcam.service.avoidance.ForegroundAppMonitor
import io.github.hyird.evcam.service.avoidance.ForegroundTargetDetector
import io.github.hyird.evcam.service.display.DisplayPowerController
import io.github.hyird.evcam.service.display.DisplayPowerOrchestrator
import io.github.hyird.evcam.service.keepalive.KeepAliveOrchestrator
import io.github.hyird.evcam.service.keepalive.ManualExit
import io.github.hyird.evcam.service.preview.BlindSpotController
import io.github.hyird.evcam.service.preview.FisheyePreviewController
import io.github.hyird.evcam.service.preview.PreviewLeaseManager
import io.github.hyird.evcam.service.preview.PreviewLeaseManager.Owner.BLIND_SPOT
import io.github.hyird.evcam.service.recording.RecordingTrip
import io.github.hyird.evcam.service.status.RecordingUiState
import io.github.hyird.evcam.service.status.ServiceStatusReporter
import io.github.hyird.evcam.service.status.UiVisibilityOrchestrator
import io.github.hyird.evcam.vehicle.VehicleSignals
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Construction wires dependencies only. Receivers and producers start after every consumer exists. */
internal class CameraServiceRuntime(
    private val service: CameraForegroundService,
    private val scope: CoroutineScope,
    private val status: ServiceStatusReporter,
) : CameraServiceUiApi, BlindSpotPreviewServiceApi, AutoCloseable {
    private var closed = false
    private var lastWanted: Boolean? = null
    private var lastRequested: Boolean? = null
    private val engine = CameraEngine(service, scope, status::publish)
    private val storage = StorageEvents(service, scope, engine::reloadStorage)
    private val display = DisplayPowerController(
        service, scope, requireNotNull(service.getSystemService(PowerManager::class.java)).isInteractive,
        onDisplayOff = ::displayOff,
        onDisplayOn = ::displayOn,
    )
    private val ui = UiVisibilityOrchestrator(service, engine::setMainPreviewVisible)
    private val leases = PreviewLeaseManager(engine, display::isOn)
    private val fisheye = FisheyePreviewController(
        service, engine, leases, display::isOn, ::blindSpotActive, status::showToast,
    )
    private val blindSpot = BlindSpotController(
        context = service,
        scope = scope,
        isDisplayPowerOn = display::isOn,
        isUiVisible = ui::isVisible,
        shouldAvoidWindow = ::avoidBlindSpot,
        avoidanceTarget = ::avoidanceTarget,
        previewIndexForSide = engine::previewIndexForPosition,
        previewDescription = engine::previewDescription,
        attachPreview = { index, surface, correction -> leases.attach(index, surface, BLIND_SPOT, correction) },
        updatePrimaryCorrection = leases::updateBlindSpotCorrection,
        detachPreview = leases::detach,
        previewInputSize = engine::previewInputSize,
        renderedFrames = engine::previewRenderedFrames,
        hideFisheyePreview = fisheye::hide,
        hideUi = ui::hideForAvoidance,
        showToast = status::showToast,
        attachSecondaryPreview = engine::attachSecondaryPreviewSurface,
        detachSecondaryPreview = engine::detachSecondaryPreviewSurface,
        setSecondaryPreviewCorrection = engine::setSecondaryPreviewCorrection,
    )
    private val signals = VehicleSignals(scope, blindSpot::onTurnSignal) {
        if (display.isOn()) {
            if (ui.isVisible) ui.hideForAvoidance() else ui.showFromCustomKey()
        }
    }
    private val trip = RecordingTrip(service)
    private val recording = RecordingIntentPolicy(startupPolicy().autoStartRecording, trip.restore())
    private val avoidance = AvoidanceController(
        context = service,
        targetDetector = ForegroundTargetDetector(scope, ForegroundAppMonitor(service)),
        isDisplayPowerOn = display::isOn,
        isUiVisible = ui::isVisible,
        onHideBlindSpot = blindSpot::hide,
        onHideFisheye = fisheye::hide,
        onHideUi = {
            ui.hideForAvoidance()
            status.updatePreviewPaused(true)
        },
        onRestoreUi = {
            status.updatePreviewPaused(false)
            ui.restoreFromAvoidance()
        },
        onRecordingConditions = ::updateRecordingConditions,
        showToast = status::showToast,
    )
    private val powerPolicy = DisplayPowerOrchestrator(
        display = display,
        engine = engine,
        avoidance = avoidance,
        suspendRecording = { updateRecordingConditions(null) },
        clearPreviews = ::clearPreviews,
        saveLog = AppLog::saveToPersistentLog,
    )
    private val keepAlive = KeepAliveOrchestrator(service, display::isOn)
    private val permissions = PermissionPatrol(
        scope = scope,
        inspect = { AdbPermissionHelper(service).inspectPermissions() },
        checkRoot = { AdbPermissionHelper(service).checkAdbRoot(startupPolicy().autoOptimizeG2d) },
    )
    private val settings = SettingsRuntimeCoordinator(
        context = service,
        engine = engine,
        blindSpot = blindSpot,
        signals = signals,
        avoidance = avoidance,
        keepAlive = keepAlive,
        onAutoOptimizeG2dEnabled = {
            if (!closed && display.isOn()) {
                scope.launch {
                    try {
                        AdbPermissionHelper(service).checkAdbRoot(autoOptimizeG2d = true)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                    }
                }
            }
        },
    ) {
        if (recording.automatic != it) {
            recording.automatic = it
            applyRecordingIntent()
        }
    }

    override val uiState: StateFlow<RecordingUiState> get() = status.uiState

    fun start() {
        storage.start()
        powerPolicy.start()
        status.updateIntent(recording.wanted, recording.requested)
        settings.start(scope)
        signals.setActive(display.isOn())
        keepAlive.start()
        if (display.isOn()) permissions.start()
    }

    fun execute(command: CameraCommand, coldStart: Boolean = false) {
        if (closed) return
        when (command) {
            CameraCommand.ToggleRecording -> toggleManually(coldStart)
            is CameraCommand.ShowFisheye -> fisheye.show(command.index)
            CameraCommand.HideFisheye -> fisheye.hide()
            is CameraCommand.ShowBlindSpot -> blindSpot.showPreview(command.side.position)
            CameraCommand.HideBlindSpot -> blindSpot.hide()
        }
    }

    private fun displayOff(action: String?) {
        if (closed) return
        permissions.stop()
        signals.setActive(false)
        powerPolicy.handleDisplayOff(action)
        status.updatePreviewPaused(false)
        keepAlive.refresh()
    }

    private fun displayOn(action: String?) {
        if (closed) return
        powerPolicy.handleDisplayOn(action)
        keepAlive.refresh()
        signals.setActive(true)
        permissions.start()
    }

    private fun startupPolicy() = SettingsRepository.startupPolicy(service)
    private fun blindSpotActive(): Boolean = blindSpot.activeCameraIndex >= 0
    private fun avoidBlindSpot(): Boolean = avoidance.shouldAvoidBlindSpotWindow()
    private fun avoidanceTarget(): String? = avoidance.activeTarget

    private fun updateRecordingConditions(active: SettingsSnapshot.Avoidance?) {
        recording.setConditions(display.isOn(), active)
        status.updatePreviewPaused(avoidance.isMainPreviewPaused)
        applyRecordingIntent()
    }

    private fun applyRecordingIntent() {
        if (lastWanted != recording.wanted || lastRequested != recording.requested) {
            lastWanted = recording.wanted
            lastRequested = recording.requested
            AppLog.i(
                "CameraService",
                "recording intent wanted=${recording.wanted} requested=${recording.requested} displayOn=${display.isOn()} avoidance=${avoidance.activeTarget}",
            )
        }
        engine.setRecordingRequested(recording.requested)
        status.updateIntent(recording.wanted, recording.requested)
    }

    private fun toggleManually(coldStart: Boolean) {
        if (coldStart) recording.requestManually(true) else recording.toggle()
        trip.save(recording.wanted)
        applyRecordingIntent()
        if (recording.wanted && !recording.requested) status.showToast("已请求录制，暂停解除后自动开始")
    }

    private fun clearPreviews() {
        blindSpot.hide()
        fisheye.hide()
        leases.clear()
    }

    fun handleTaskRemoved() {
        AppLog.i("CameraService", "task removed")
        keepAlive.handleTaskRemoved()
    }
    override fun toggleRecording() = execute(CameraCommand.ToggleRecording)
    override fun setUiVisibility(visible: Boolean, hideListener: (() -> Unit)?) = ui.setVisible(visible, hideListener)

    override fun ensureReadyAfterPermissions() {
        if (!closed && display.isOn()) engine.setCameraAccessAllowed(true)
    }

    override fun previewInputSize(index: Int): Size? = engine.previewInputSize(index)
    override fun previewIndexForPosition(position: String) = engine.previewIndexForPosition(position)
    override fun previewRenderedFrames(index: Int) = engine.previewRenderedFrames(index)
    override fun attachCompositePreviewSurface(surface: Surface) = engine.attachCompositePreviewSurface(surface)
    override fun detachCompositePreviewSurface(surface: Surface) = engine.detachCompositePreviewSurface(surface)

    override fun attachBlindSpotPreviewSurface(index: Int, surface: Surface, correction: BlindSpotCorrection) =
        leases.attach(index, surface, BLIND_SPOT, correction)

    override fun updateBlindSpotPreviewCorrection(index: Int, correction: BlindSpotCorrection) =
        leases.updateBlindSpotCorrection(index, correction)

    override fun detachBlindSpotPreviewSurface(index: Int, surface: Surface) = leases.detach(index, surface)
    override fun dismissBlindSpotSession(sessionId: Long) = blindSpot.dismissSession(sessionId)

    override fun shutdownFromUi() {
        if (closed) return
        AppLog.i("CameraService", "shutdown requested from UI")
        ManualExit.mark(service)
        service.shutdown()
    }

    override fun close() {
        if (closed) return
        closed = true
        settings.stop()
        permissions.stop()
        storage.close()
        display.unregister()
        avoidance.stop()
        signals.close()
        clearPreviews()
        status.close()
        keepAlive.close()
        engine.close()
        scope.cancel()
        AppLog.saveToPersistentLog()
    }
}
