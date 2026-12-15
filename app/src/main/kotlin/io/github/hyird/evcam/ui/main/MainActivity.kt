package io.github.hyird.evcam.ui.main

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.hyird.evcam.databinding.ActivityMainBinding
import io.github.hyird.evcam.media.recording.TimeWatermark
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.service.CameraServiceCommands
import io.github.hyird.evcam.service.CameraServiceUiApi
import io.github.hyird.evcam.service.keepalive.ManualExit
import io.github.hyird.evcam.ui.playback.VideoPlaybackActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var previewBinder: MainPreviewBinder
    private lateinit var recordingUi: MainRecordingUiController
    private val smallWindowGuard = MainSmallWindowGuard(this)
    private val serviceBinder = MainCameraServiceBinder(this, ::onServiceChanged)
    private var service: CameraServiceUiApi? = null
    private var uiStateCollector: Job? = null
    private val requestCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) {
            recordingUi.render(null, "相机权限未授予，点按录制按钮重新授权")
        } else if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            serviceBinder.startAndBind()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(this)
        if (smallWindowGuard.closeIfLaunchedInSmallWindow("create")) return
        if (!acceptLaunch(intent, savedInstanceState == null)) return
        addOnMultiWindowModeChangedListener {
            if (it.isInMultiWindowMode) smallWindowGuard.closeIfLaunchedInSmallWindow("multi-window")
        }
        binding = ActivityMainBinding.inflate(layoutInflater)
        binding.root.setOnApplyWindowInsetsListener { view, insets ->
            val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        setContentView(binding.root)
        previewBinder = MainPreviewBinder(binding) { service }
        recordingUi = MainRecordingUiController(binding, lifecycleScope)
        recordingUi.render(null)
        binding.textureFront.addOnLayoutChangeListener { view, _, _, _, _, left, top, right, bottom ->
            if (view.width <= 0 || view.height <= 0) return@addOnLayoutChangeListener
            if (view.width == right - left && view.height == bottom - top) return@addOnLayoutChangeListener
            val layout = TimeWatermark.Layout(view.width, view.height)
            layout.applyStyle(binding.tvDatetime)
            binding.timeRow.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                marginStart = layout.left
                topMargin = layout.top
            }
            binding.tvDatetime.updateLayoutParams {
                width = layout.labelWidth
                height = layout.lineHeight
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    binding.tvDatetime.text = TimeWatermark.format()
                    delay(TimeWatermark.nextSecondDelayMs())
                }
            }
        }
        binding.btnStartRecord.setOnClickListener {
            if (!hasCameraPermission()) requestCamera.launch(Manifest.permission.CAMERA)
            else service?.toggleRecording() ?: Toast.makeText(this, "相机服务启动中", Toast.LENGTH_SHORT).show()
        }
        binding.btnExit.setOnClickListener { startActivity(Intent(this, VideoPlaybackActivity::class.java)) }
        binding.btnClose.setOnClickListener {
            service?.shutdownFromUi() ?: CameraServiceCommands.stop(this)
            serviceBinder.unbind()
            finishAndRemoveTask()
        }
        if (savedInstanceState == null && !hasCameraPermission()) requestCamera.launch(Manifest.permission.CAMERA)
    }

    override fun onResume() {
        super.onResume()
        if (!::binding.isInitialized || smallWindowGuard.closeIfLaunchedInSmallWindow("resume")) return
        if (ManualExit.isActive(this)) {
            finish()
            return
        }
        smallWindowGuard.restoreMainWindowMode()
        if (hasCameraPermission()) serviceBinder.startAndBind()
        else recordingUi.render(null, "相机权限未授予，点按录制按钮重新授权")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) smallWindowGuard.closeIfLaunchedInSmallWindow("focus")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (acceptLaunch(intent, fresh = true)) setIntent(intent)
    }

    private fun acceptLaunch(intent: Intent, fresh: Boolean): Boolean {
        if (fresh && !MainActivityLauncher.isServiceLaunch(intent)) {
            ManualExit.resume(this)
        }
        if (ManualExit.isActive(this)) {
            finish()
            return false
        }
        return true
    }

    override fun onStop() {
        serviceBinder.unbind()
        super.onStop()
    }

    override fun onDestroy() {
        AppLog.saveToPersistentLog()
        super.onDestroy()
    }

    private fun hasCameraPermission() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun onServiceChanged(camera: CameraServiceUiApi?) {
        if (service === camera) return
        uiStateCollector?.cancel()
        uiStateCollector = null
        service?.let { previous ->
            previewBinder.unbind()
            previous.setUiVisibility(false, null)
            recordingUi.render(null)
        }
        service = camera
        if (camera == null) return
        camera.ensureReadyAfterPermissions()
        camera.setUiVisibility(true) { moveTaskToBack(true) }
        previewBinder.bind()
        uiStateCollector = lifecycleScope.launch {
            camera.uiState.collect { state ->
                recordingUi.render(state)
                previewBinder.render(state)
            }
        }
    }
}
