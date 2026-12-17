package io.github.hyird.evcam.ui.playback

import android.widget.SeekBar
import io.github.hyird.evcam.databinding.ActivityVideoPlaybackBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class PlaybackProgressController(
    private val binding: ActivityVideoPlaybackBinding,
    private val scope: CoroutineScope,
) {
    private var updater: Job? = null
    private var userSeeking = false

    fun attach() {
        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) binding.currentTime.text = PlaybackTimeFormatter.formatDuration(progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                userSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                if (!userSeeking) return
                val target = seekBar?.progress ?: 0
                binding.videoFront.seekTo(target)
                binding.currentTime.text = PlaybackTimeFormatter.formatDuration(target)
                userSeeking = false
            }
        })
    }

    fun start() {
        if (updater?.isActive == true) return
        updater = scope.launch {
            while (isActive) {
                if (!userSeeking) {
                    val pos = binding.videoFront.currentPosition.coerceAtLeast(0)
                    binding.currentTime.text = PlaybackTimeFormatter.formatDuration(pos)
                    binding.seekBar.progress = pos.coerceAtMost(binding.seekBar.max.coerceAtLeast(1))
                }
                delay(UPDATE_INTERVAL_MS)
            }
        }
    }

    fun stop() {
        updater?.cancel()
        updater = null
    }

    fun reset() {
        userSeeking = false
        binding.currentTime.text = "00:00"
        binding.totalTime.text = "00:00"
        binding.seekBar.progress = 0
        binding.seekBar.max = 100
    }

    private companion object {
        private const val UPDATE_INTERVAL_MS = 1_000L
    }
}
