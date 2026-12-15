package io.github.hyird.evcam.service

import android.content.Context
import android.content.Intent
import io.github.hyird.evcam.domain.camera.CameraCommand
import io.github.hyird.evcam.service.keepalive.ManualExit
import java.security.SecureRandom

internal object CameraServiceCommands {
    const val ACTION_KEEP_ALIVE = "io.github.hyird.evcam.action.KEEP_ALIVE"
    private const val ARGUMENT = "camera.argument"
    private const val GENERATION = "camera.generation"
    private const val AUTOMATIC = "camera.automatic"
    private const val TOKEN = "camera.token"

    // Ephemeral process-local capability token prevents untrusted external apps from
    // spoofing internal CameraCommand actions against the exported KEEP_ALIVE service.
    private val processToken: Long = SecureRandom().nextLong()

    fun isExternalKeepAlive(intent: Intent?): Boolean = intent?.action == ACTION_KEEP_ALIVE

    fun acceptStart(context: Context, intent: Intent?): Boolean {
        val externalKeepAlive = isExternalKeepAlive(intent)
        val hasTrustedToken = intent?.hasExtra(TOKEN) == true && intent.getLongExtra(TOKEN, 0L) == processToken
        if (intent?.action != null && !externalKeepAlive && !hasTrustedToken) {
            return false
        }
        val generation = if (intent != null && hasTrustedToken && intent.hasExtra(GENERATION)) {
            intent.getLongExtra(GENERATION, -1L)
        } else {
            ManualExit.generation(context)
        }
        val automatic = intent == null || externalKeepAlive || !hasTrustedToken || intent.getBooleanExtra(AUTOMATIC, false)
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

    fun showFisheyePreview(context: Context, cameraIndex: Int) = send(context, CameraCommand.ShowFisheye(cameraIndex))
    fun hideFisheyePreview(context: Context) = send(context, CameraCommand.HideFisheye)

    fun showBlindSpotPreview(context: Context, side: String) {
        val position = CameraCommand.Side.entries.firstOrNull { it.position == side } ?: return
        send(context, CameraCommand.ShowBlindSpot(position))
    }

    fun hideBlindSpotPreview(context: Context) = send(context, CameraCommand.HideBlindSpot)

    fun decode(intent: Intent): CameraCommand? {
        if (isExternalKeepAlive(intent)) return null
        if (!intent.hasExtra(TOKEN) || intent.getLongExtra(TOKEN, 0L) != processToken) return null
        return CameraCommand.decode(intent.action, intent.getStringExtra(ARGUMENT))
    }

    private fun send(context: Context, command: CameraCommand) {
        if (ManualExit.isActive(context) || CameraForegroundService.deliver(command)) return
        if (command == CameraCommand.HideFisheye || command == CameraCommand.HideBlindSpot) return
        val intent = serviceIntent(context).setAction(command.action)
        command.argument?.let { intent.putExtra(ARGUMENT, it) }
        context.startForegroundService(intent)
    }

    private fun serviceIntent(context: Context, generation: Long = ManualExit.generation(context)) =
        Intent(context, CameraForegroundService::class.java)
            .putExtra(GENERATION, generation)
            .putExtra(TOKEN, processToken)
}
