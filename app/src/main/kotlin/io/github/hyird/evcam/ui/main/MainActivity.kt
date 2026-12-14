package io.github.hyird.evcam.ui.main

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowInsets
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_AUTO_START_FROM_BOOT = "auto_start_from_boot"
        const val EXTRA_SILENT_MODE = "silent_mode"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var previewBinder: MainPreviewBinder
    private lateinit var recordingUi: MainRecordingUiController
    private val smallWindowGuard = MainSmallWindowGuard(this)
    private val serviceBinder = MainCameraServiceBinder(this, ::onServiceChanged)
    private var service: CameraServiceUiApi? = null
    private var hideWhenRecording = false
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
        previewBinder = MainPreviewBinder(binding, lifecycleScope) { service }
        recordingUi = MainRecordingUiController(binding, lifecycleScope)
        recordingUi.render(null)
        TimeWatermark.applyStyle(binding.tvDatetime)
        binding.tvDatetime.setHorizontallyScrolling(false)
        binding.tvDatetime.setShadowLayer(4f, 0f, 1f, android.graphics.Color.BLACK)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    binding.tvDatetime.text = TimeWatermark.format()
                    delay(TimeWatermark.nextSecondDelayMs())
                }
            }
        }
        binding.btnStartRecord.setOnClickListener {
            hideWhenRecording = false
            if (!hasCameraPermission()) requestCamera.launch(Manifest.permission.CAMERA)
            else service?.toggleRecording() ?: Toast.makeText(this, "相机服务启动中", Toast.LENGTH_SHORT).show()
        }
        binding.btnLockRecording.setOnClickListener { service?.lockRecording() }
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
        val boot = intent.getBooleanExtra(EXTRA_AUTO_START_FROM_BOOT, false)
        val silent = intent.getBooleanExtra(EXTRA_SILENT_MODE, false)
        if (fresh && !boot && !silent && !MainActivityLauncher.isServiceLaunch(intent)) {
            ManualExit.resume(this)
        }
        if (ManualExit.isActive(this)) {
            finish()
            return false
        }
        // Boot is an automatic launch, never a manual recording command.
        hideWhenRecording = boot && silent
        return true
    }

    override fun onPause() {
        serviceBinder.unbind()
        super.onPause()
    }

    override fun onDestroy() {
        AppLog.saveToPersistentLog()
        super.onDestroy()
    }

    private fun hasCameraPermission() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun onServiceChanged(camera: CameraServiceUiApi?) {
        if (service === camera) return
        service?.let { previous ->
            previous.setUiStatusListener(null)
            previewBinder.unbind()
            previous.setUiVisibility(false, null)
            recordingUi.render(null)
        }
        service = camera
        if (camera == null) return
        camera.ensureReadyAfterPermissions()
        camera.setUiVisibility(true) { moveTaskToBack(true) }
        previewBinder.bind()
        camera.setUiStatusListener { status ->
            recordingUi.render(status)
            previewBinder.updatePlaceholders()
            if (hideWhenRecording && (status.camera.recording || !status.wanted)) {
                hideWhenRecording = false
                moveTaskToBack(true)
            }
        }
    }
}
