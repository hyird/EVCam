package io.github.hyird.evcam.service

import android.content.Context
import android.content.Intent
import io.github.hyird.evcam.domain.camera.CameraCommand
import io.github.hyird.evcam.domain.settings.SettingsCategory
import io.github.hyird.evcam.service.keepalive.KeepAliveStarter
import io.github.hyird.evcam.service.keepalive.ManualExit

internal object CameraServiceCommands {
    private const val ARGUMENT = "camera.argument"
    private const val GENERATION = "camera.generation"
    private const val AUTOMATIC = "camera.automatic"

    // Recheck on delivery: a queued start can outlive both stopService() and a settings change.
    fun acceptStart(context: Context, intent: Intent?): Boolean {
        val generation = if (intent?.hasExtra(GENERATION) == true) intent.getLongExtra(GENERATION, -1L)
        else ManualExit.generation(context)
        val automatic = intent == null || intent.getBooleanExtra(AUTOMATIC, false)
        return ManualExit.accepts(context, generation, automatic)
    }

    fun start(context: Context) {
        if (!ManualExit.isActive(context)) context.startForegroundService(serviceIntent(context))
    }

    fun startAutomatically(context: Context, generation: Long) {
        if (CameraForegroundService.isRunning || !ManualExit.canRestart(context, generation)) return
        context.startForegroundService(serviceIntent(context, generation).putExtra(AUTOMATIC, true))
    }

    fun stop(context: Context) {
        ManualExit.mark(context)
        context.stopService(serviceIntent(context))
    }

    fun toggleRecording(context: Context) = send(context, CameraCommand.ToggleRecording)

    fun notifySettingsChanged(context: Context, category: SettingsCategory) {
        if (!CameraForegroundService.deliver(CameraCommand.SettingsChanged(category)) && category == SettingsCategory.STARTUP) {
            KeepAliveStarter.setEnabled(context, ManualExit.canRestart(context))
        }
    }

    fun showFisheyePreview(context: Context, cameraIndex: Int) = send(context, CameraCommand.ShowFisheye(cameraIndex))
    fun hideFisheyePreview(context: Context) = send(context, CameraCommand.HideFisheye)

    fun showBlindSpotPreview(context: Context, side: String) {
        val position = CameraCommand.Side.entries.firstOrNull { it.position == side } ?: return
        send(context, CameraCommand.ShowBlindSpot(position))
    }

    fun hideBlindSpotPreview(context: Context) = send(context, CameraCommand.HideBlindSpot)

    fun decode(intent: Intent): CameraCommand? = CameraCommand.decode(intent.action, intent.getStringExtra(ARGUMENT))

    private fun send(context: Context, command: CameraCommand) {
        if (ManualExit.isActive(context) || CameraForegroundService.deliver(command)) return
        if (command == CameraCommand.HideFisheye || command == CameraCommand.HideBlindSpot) return
        val intent = serviceIntent(context).setAction(command.action)
        command.argument?.let { intent.putExtra(ARGUMENT, it) }
        context.startForegroundService(intent)
    }

    private fun serviceIntent(context: Context, generation: Long = ManualExit.generation(context)) =
        Intent(context, CameraForegroundService::class.java).putExtra(GENERATION, generation)
}
