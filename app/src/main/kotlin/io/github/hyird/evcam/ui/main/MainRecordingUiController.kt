package io.github.hyird.evcam.ui.main

import android.animation.ObjectAnimator
import android.text.method.ScrollingMovementMethod
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.view.isVisible
import io.github.hyird.evcam.databinding.ActivityMainBinding
import io.github.hyird.evcam.service.status.RecordingUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class MainRecordingUiController(
    private val binding: ActivityMainBinding,
    private val scope: CoroutineScope,
) {
    private var indicator: Job? = null

    init {
        binding.tvRecordingStats.movementMethod = ScrollingMovementMethod.getInstance()
    }

    fun render(state: RecordingUiState?, unavailable: String = "正在连接相机服务") {
        val recording = state?.camera?.recording == true
        val action = when {
            state?.wanted != true -> "开始录制"
            recording -> "停止录制"
            else -> "取消录制"
        }
        if (binding.recordAction.text != action) {
            binding.recordAction.text = action
            binding.btnStartRecord.contentDescription = action
        }
        binding.btnStartRecord.isChecked = recording
        val label = state?.label ?: "未连接"
        if (binding.tvRecordingStateText.text != label) binding.tvRecordingStateText.text = label
        binding.tvRecordingStats.text = state?.camera?.text ?: unavailable
        binding.btnLockRecording.isVisible = recording
        binding.btnLockRecording.isEnabled = state?.canLock == true
        binding.btnLockRecording.text = when {
            state?.camera?.locked == true -> "已锁定"
            state?.locking == true -> "锁定中"
            else -> "紧急锁定"
        }
        binding.recordingDot.isVisible = recording
        binding.normalRecordingProgress.isVisible = recording
        if (recording && indicator == null) {
            indicator = scope.launch { animateRecording() }
        } else if (!recording) {
            indicator?.cancel()
            indicator = null
        }
    }

    private suspend fun animateRecording() {
        val rotation = ObjectAnimator.ofFloat(binding.normalRecordingProgress, View.ROTATION, 0f, 360f).apply {
            duration = 3_000L
            repeatCount = ObjectAnimator.INFINITE
            interpolator = LinearInterpolator()
            start()
        }
        try {
            while (true) {
                delay(BLINK_INTERVAL_MS)
                binding.recordingDot.alpha = 1f - binding.recordingDot.alpha
            }
        } finally {
            rotation.cancel()
            binding.normalRecordingProgress.rotation = 0f
            binding.recordingDot.alpha = 1f
        }
    }

    private companion object {
        const val BLINK_INTERVAL_MS = 650L
    }
}
