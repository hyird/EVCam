package io.github.hyird.evcam.ui.blindspot

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.view.TextureView
import androidx.appcompat.app.AppCompatActivity
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.service.BlindSpotPreviewServiceApi
import io.github.hyird.evcam.service.CameraForegroundService

internal class BlindSpotSmallWindowServiceBinder(
    private val activity: AppCompatActivity,
    private val currentTarget: () -> BlindSpotSmallWindowTarget,
    private val onConnected: () -> Unit,
) {
    private var bound = false
    private var service: BlindSpotPreviewServiceApi? = null
    private var surfaceController: BlindSpotPreviewSurfaceController? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (!bound || activity.isFinishing || activity.isDestroyed) return
            val camera = (binder as CameraForegroundService.LocalBinder).blindSpotApi()
            detach()
            service = camera
            surfaceController = BlindSpotPreviewSurfaceController(
                attachPreview = camera::attachBlindSpotPreviewSurface,
                detachPreview = camera::detachBlindSpotPreviewSurface,
                previewInputSize = camera::previewInputSize,
            )
            onConnected()
            val target = currentTarget()
            AppLog.i(TAG, "service connected side=${target.side} index=${target.cameraIndex}")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            detach()
            surfaceController = null
            service = null
            AppLog.w(TAG, "service disconnected")
        }
    }

    fun bind() {
        bound = activity.bindService(
            Intent(activity, CameraForegroundService::class.java),
            connection,
            Context.BIND_AUTO_CREATE,
        )
    }

    fun unbind() {
        if (!bound) return
        bound = false
        detach()
        surfaceController = null
        service = null
        activity.unbindService(connection)
    }

    fun previewRenderedFrames(index: Int): Long = service?.previewRenderedFrames(index) ?: 0L

    fun previewIndexForPosition(side: String): Int? = service?.previewIndexForPosition(side)

    fun attachIfReady(cameraIndex: Int, textureView: TextureView?) {
        val texture = textureView ?: return
        if (cameraIndex < 0 || !texture.isAvailable) return
        val surfaceTexture = texture.surfaceTexture ?: return
        surfaceController?.attach(cameraIndex, surfaceTexture)
    }

    fun detach() {
        surfaceController?.detach()
    }

    private companion object {
        private const val TAG = "BlindSpotSmallWindow"
    }
}
