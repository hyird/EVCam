package io.github.hyird.evcam.ui.main

import android.animation.ObjectAnimator
import android.text.method.ScrollingMovementMethod
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.view.isVisible
import io.github.hyird.evcam.databinding.ActivityMainBinding
import io.github.hyird.evcam.domain.camera.RecordingPhase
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
    private var expanded = false
    private var details = ""
    private var warning = ""

    init {
        binding.tvRecordingStats.movementMethod = ScrollingMovementMethod.getInstance()
        binding.fpsFront.setOnClickListener {
            expanded = !expanded
            updateStats()
        }
    }

    private fun updateStats() {
        val message = if (expanded) details else warning
        binding.tvRecordingStats.isVisible = message.isNotEmpty()
        if (binding.tvRecordingStats.text != message) binding.tvRecordingStats.text = message
    }

    fun render(state: RecordingUiState?, unavailable: String = "正在连接相机服务") {
        val recording = state?.camera?.recording == true
        val action = when {
            state?.wanted != true -> "开始录制"
            recording -> "停止录制"
            else -> "取消录制"
        }
        binding.btnStartRecord.contentDescription = action
        binding.btnStartRecord.isChecked = recording
        binding.tvRecordingPill.isVisible = recording || state?.wanted == true
        val label = state?.label ?: "未连接"
        if (binding.tvRecordingStateText.text != label) binding.tvRecordingStateText.text = label
        details = state?.camera?.text ?: unavailable
        warning = when (state?.camera?.phase) {
            null -> unavailable
            RecordingPhase.FAILED, RecordingPhase.RECOVERING -> state.camera.notice.ifEmpty { details }
            else -> ""
        }
        updateStats()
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
