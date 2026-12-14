package io.github.hyird.evcam.ui.playback

import android.app.Activity
import android.net.Uri
import android.view.View
import android.widget.Toast
import android.widget.VideoView
import io.github.hyird.evcam.R
import io.github.hyird.evcam.databinding.ActivityVideoPlaybackBinding
import kotlinx.coroutines.CoroutineScope
import java.io.File

internal class PlaybackPlayerController(
    private val activity: Activity,
    scope: CoroutineScope,
    private val binding: ActivityVideoPlaybackBinding,
    private val images: PlaybackThumbnailLoader,
    private val onSnapshotRequested: () -> Unit,
    private val onLockRequested: () -> Unit,
    private val onDeleteRequested: () -> Unit,
) {
    private val chrome = PlaybackPlayerChrome(activity, binding)
    private val progress = PlaybackProgressController(binding, scope)
    private var selected: VideoGroup? = null
    private var cancelPreview: (() -> Unit)? = null
    private var playWhenPrepared = false
    val showingPlayer: Boolean get() = chrome.showingPlayer

    fun attach() {
        binding.btnPlayPause.setOnClickListener { togglePlayback() }
        binding.btnPlayerBack.setOnClickListener { showListMode(stopPlayback = true) }
        binding.btnSnapshot.setOnClickListener { onSnapshotRequested() }
        binding.btnPlayerLock.setOnClickListener { onLockRequested() }
        binding.btnPlayerDelete.setOnClickListener { onDeleteRequested() }
        binding.gridContainer.setOnClickListener { togglePlayerUi() }
        binding.videoFront.setOnClickListener { togglePlayerUi() }
        binding.photoPreview.setOnClickListener { togglePlayerUi() }
        binding.placeholderFront.setOnClickListener { togglePlayerUi() }
        chrome.installInsetsListener()
        progress.attach()
        binding.videoFront.setOnErrorListener { _, _, _ ->
            if (showingPlayer && currentVideo != null) {
                showPlaybackError("视频无法播放或文件未完成: ${currentVideo?.name}")
            }
            true
        }
    }

    fun destroy() {
        clearSelection()
        chrome.destroy()
        progress.stop()
        binding.seekBar.setOnSeekBarChangeListener(null)
        binding.videoFront.apply {
            setOnPreparedListener(null)
            setOnCompletionListener(null)
            setOnErrorListener(null)
            stopPlayback()
        }
        binding.photoPreview.setImageDrawable(null)
    }

    fun pauseForLifecycle() {
        chrome.exitPlayerImmersive()
        pausePlayback()
    }

    fun clearSelection() {
        selected = null
        cancelPendingPlayback()
    }

    private fun cancelPendingPlayback() {
        playWhenPrepared = false
        cancelPreview?.invoke()
        cancelPreview = null
    }

    val currentVideo: File? get() = selected?.takeUnless { it.isPhoto }?.file
    val currentLocked: Boolean get() = selected?.entry?.locked == true
    var editing = false
        set(value) {
            field = value
            updateEditActions()
        }

    fun updateLock(file: File, locked: Boolean) {
        val group = selected ?: return
        if (file != currentVideo || locked == currentLocked) return
        selected = VideoGroup(group.entry.copy(locked = locked), isPhoto = false)
        updateEditActions()
    }

    private fun updateEditActions() {
        binding.btnPlayerLock.apply {
            text = if (currentLocked) "解锁" else "锁定"
            contentDescription = if (currentLocked) "已锁定，点击解锁录像" else "锁定录像，防止循环覆盖"
            isEnabled = !editing
            alpha = if (isEnabled) 1f else 0.4f
        }
        binding.btnPlayerDelete.apply {
            isEnabled = !editing && !currentLocked
            alpha = if (isEnabled) 1f else 0.4f
            contentDescription = if (currentLocked) "请先解锁再删除" else "删除"
        }
    }

    fun stopCurrentPlaybackUi() {
        progress.stop()
        binding.videoFront.stopPlayback()
        binding.videoFront.visibility = View.VISIBLE
        binding.photoPreview.visibility = View.GONE
        binding.photoPreview.setImageDrawable(null)
        binding.placeholderFront.visibility = View.VISIBLE
        setPlaybackButtonState(playing = false)
        progress.reset()
    }

    fun showListMode(stopPlayback: Boolean, animate: Boolean = true) {
        cancelPendingPlayback()
        chrome.showListMode(stopPlayback, animate) { stopCurrentPlaybackUi() }
    }

    fun play(group: VideoGroup) {
        cancelPendingPlayback()
        selected = group
        if (group.isPhoto) {
            showPhoto(group)
            return
        }
        updateEditActions()
        chrome.showPlayerMode(photoMode = false)
        updatePlayerTitle(group)
        playFile(binding.videoFront, group.file)
    }

    fun exitPlayerImmersive() {
        chrome.exitPlayerImmersive()
    }

    fun pausePlayback() {
        playWhenPrepared = false
        binding.videoFront.pause()
        progress.stop()
        setPlaybackButtonState(playing = false)
    }

    private fun playFile(view: VideoView, file: File) {
        // The scanner already validated the file. A removed volume is reported by VideoView.
        playWhenPrepared = true
        chrome.updateActionsForMode(isPhoto = false)
        binding.photoPreview.visibility = View.GONE
        binding.videoFront.visibility = View.VISIBLE
        binding.placeholderFront.visibility = View.GONE
        setPlaybackButtonState(playing = false)
        view.setOnPreparedListener { player ->
            if (!showingPlayer || currentVideo != file) return@setOnPreparedListener
            player.isLooping = false
            binding.totalTime.text = PlaybackTimeFormatter.formatDuration(player.duration)
            binding.seekBar.max = player.duration.coerceAtLeast(1)
            binding.seekBar.progress = 0
            binding.currentTime.text = "00:00"
            if (playWhenPrepared) startPlayback()
        }
        view.setOnCompletionListener {
            if (!showingPlayer || currentVideo != file) return@setOnCompletionListener
            playWhenPrepared = false
            setPlaybackButtonState(playing = false)
            progress.stop()
            binding.seekBar.progress = binding.seekBar.max
            binding.currentTime.text = binding.totalTime.text
        }
        view.setVideoURI(Uri.fromFile(file))
    }

    private fun showPlaybackError(message: String) {
        binding.videoFront.stopPlayback()
        progress.stop()
        binding.videoFront.visibility = View.VISIBLE
        binding.photoPreview.visibility = View.GONE
        binding.placeholderFront.visibility = View.VISIBLE
        setPlaybackButtonState(playing = false)
        progress.reset()
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }

    private fun togglePlayback() {
        if (selected?.isPhoto == true) return
        if (binding.videoFront.isPlaying) {
            pausePlayback()
        } else {
            startPlayback()
        }
    }

    private fun updatePlayerTitle(group: VideoGroup) {
        binding.playerTitleDate.text = group.displayDate
        binding.playerTitleTime.text = group.displayTime
    }

    private fun togglePlayerUi() {
        chrome.togglePlayerUi(photoMode = selected?.isPhoto == true)
    }

    private fun setPlaybackButtonState(playing: Boolean) {
        binding.btnPlayPause.setImageResource(if (playing) R.drawable.player_ic_pause else R.drawable.player_ic_play)
        binding.btnPlayPause.contentDescription = if (playing) "暂停" else "播放"
    }

    private fun startPlayback() {
        if (selected?.isPhoto == true) return
        playWhenPrepared = true
        binding.videoFront.start()
        progress.start()
        setPlaybackButtonState(playing = true)
    }

    private fun showPhoto(group: VideoGroup) {
        chrome.showPlayerMode(photoMode = true)
        updatePlayerTitle(group)
        progress.stop()
        chrome.updateActionsForMode(isPhoto = true)
        binding.videoFront.stopPlayback()
        binding.videoFront.visibility = View.GONE
        binding.photoPreview.visibility = View.VISIBLE
        binding.photoPreview.setImageDrawable(null)
        binding.placeholderFront.visibility = View.GONE
        cancelPreview = images.preview(group) { bitmap ->
            cancelPreview = null
            if (bitmap != null) binding.photoPreview.setImageBitmap(bitmap)
            else Toast.makeText(activity, "图片加载失败", Toast.LENGTH_SHORT).show()
        }
        progress.reset()
        setPlaybackButtonState(playing = false)
    }
}
