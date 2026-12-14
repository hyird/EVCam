package io.github.hyird.evcam.service.display

import io.github.hyird.evcam.media.camera.CameraEngine
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.service.avoidance.AvoidanceController

internal class DisplayPowerOrchestrator(
    private val display: DisplayPowerController,
    private val engine: CameraEngine,
    private val avoidance: AvoidanceController,
    private val suspendRecording: () -> Unit,
    private val clearPreviews: () -> Unit,
    private val saveLog: () -> Unit,
) {
    fun start() {
        display.register()
        val on = display.isOn()
        if (!on) suspendRecording()
        engine.setCameraAccessAllowed(on)
        if (on) avoidance.start()
    }

    fun handleDisplayOff(action: String?) {
        AppLog.i(TAG, "display off action=$action: suspend recording and release cameras")
        suspendRecording()
        engine.setCameraAccessAllowed(false)
        avoidance.stop()
        clearPreviews()
        saveLog()
    }

    fun handleDisplayOn(action: String?) {
        AppLog.i(TAG, "display on action=$action: allow cameras and reconnect previews")
        engine.setCameraAccessAllowed(true)
        avoidance.start()
    }

    private companion object { const val TAG = "CameraService" }
}
