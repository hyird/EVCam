package io.github.hyird.evcam.ui.blindspot

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.view.Surface
import android.view.TextureView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import io.github.hyird.evcam.service.BlindSpotPreviewServiceApi
import io.github.hyird.evcam.service.CameraForegroundService
import io.github.hyird.evcam.service.preview.BlindSpotSession
import io.github.hyird.evcam.service.preview.BlindSpotWindow
import io.github.hyird.evcam.service.preview.BlindSpotWindowRequest
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** A stale Activity launch must neither restart the service nor acquire a replacement window. */
internal class BlindSpotSmallWindowServiceBinder(
    private val activity: AppCompatActivity,
    private val render: (BlindSpotSession?) -> Unit,
) : ServiceConnection {
    private var bound = false
    private lateinit var request: BlindSpotWindowRequest
    private var service: BlindSpotPreviewServiceApi? = null
    private var window: BlindSpotWindow<Surface>? = null
    private var collector: Job? = null
    private var preview: BlindSpotPreviewSurfaceController? = null

    fun bind(id: Long) {
        if (id == 0L || !CameraForegroundService.isRunning) return render(null)
        request = BlindSpotWindowRequest(id)
        bound = activity.bindService(Intent(activity, CameraForegroundService::class.java), this, 0)
        if (!bound) render(null)
    }

    fun onLaunch(id: Long) {
        if (!bound || request.windowId == id) return
        request = BlindSpotWindowRequest(id)
        service?.let(::open)
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        if (!bound || activity.isFinishing || activity.isDestroyed) return
        val api = (binder as CameraForegroundService.LocalBinder).blindSpotApi()
        if (service === api) return
        service = api
        open(api)
    }

    private fun open(api: BlindSpotPreviewServiceApi) {
        releaseWindow()
        val owner = api.openBlindSpotWindow(request) ?: return render(null)
        window = owner
        preview = BlindSpotPreviewSurfaceController(owner, api::previewInputSize)
        collector = activity.lifecycleScope.launch {
            owner.target.collect { target ->
                if (owner !== window || activity.isFinishing || activity.isDestroyed) return@collect
                if (target == null) detach()
                render(target)
            }
        }
    }

    override fun onServiceDisconnected(name: ComponentName) {
        if (!bound) return
        releaseWindow()
        service = null
        render(null)
    }

    override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
    override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)

    fun dismiss(sessionId: Long) {
        window?.dismiss(sessionId)
    }

    fun previewRenderedFrames(index: Int): Long = service?.previewRenderedFrames(index) ?: 0L

    fun attachIfReady(view: TextureView?) {
        if (view == null || !view.isAvailable || activity.isFinishing) return
        val texture = view.surfaceTexture ?: return
        preview?.attach(texture)
    }

    fun detach() {
        preview?.detach()
    }

    private fun releaseWindow() {
        collector?.cancel()
        collector = null
        detach()
        preview = null
        window = null
    }

    fun unbind() {
        if (!bound) return
        bound = false
        releaseWindow()
        service = null
        activity.unbindService(this)
    }
}
