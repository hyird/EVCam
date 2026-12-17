package io.github.hyird.evcam.ui.playback

import android.app.Activity
import android.net.Uri
import android.view.View
import io.github.hyird.evcam.R
import io.github.hyird.evcam.databinding.ActivityVideoPlaybackBinding
import io.github.hyird.evcam.domain.storage.PlaybackEdit
import kotlinx.coroutines.CoroutineScope

/** Owns the bound views and their callbacks, not selection, playback intent or edits. */
internal class PlaybackPlayerController(
    activity: Activity,
    scope: CoroutineScope,
    private val binding: ActivityVideoPlaybackBinding,
    private val images: PlaybackThumbnailLoader,
    private val screen: PlaybackScreen,
    private val submit: (PlaybackEdit?) -> Unit,
) {
    private val chrome = PlaybackPlayerChrome(activity, binding)
    private val progress = PlaybackProgressController(binding, scope)
    private var bound: PlaybackSession? = null
    private var rendered: Transport? = null
    private var cancelPreview: (() -> Unit)? = null

    fun attach() {
        binding.btnPlayPause.setOnClickListener { bound?.let(screen::toggle) }
        binding.btnPlayerBack.setOnClickListener { screen.back() }
        binding.btnSnapshot.setOnClickListener {
            bound?.let { submit(screen.snapshot(it, binding.videoFront.currentPosition)) }
        }
        binding.btnPlayerLock.setOnClickListener { bound?.let { submit(screen.toggleLock(it)) } }
        binding.btnPlayerDelete.setOnClickListener { bound?.let(screen::askDelete) }
        val toggleUi = View.OnClickListener {
            screen.state.value.player?.let { chrome.togglePlayerUi(it.group.isPhoto) }
        }
        binding.gridContainer.setOnClickListener(toggleUi)
        binding.videoFront.setOnClickListener(toggleUi)
        binding.photoPreview.setOnClickListener(toggleUi)
        binding.placeholderFront.setOnClickListener(toggleUi)
        chrome.installInsetsListener()
        progress.attach()
    }

    fun render(state: PlaybackState) {
        val player = state.player
        if (player == null) {
            if (bound != null) release()
            if (chrome.showingPlayer) chrome.showListMode()
            return
        }
        if (bound !== player.session) {
            release()
            bound = player.session
            val group = player.group
            chrome.showPlayerMode(photoMode = group.isPhoto)
            binding.playerTitleDate.text = group.displayDate
            binding.playerTitleTime.text = group.displayTime
            binding.placeholderFront.visibility = View.GONE
            binding.videoFront.visibility = if (group.isPhoto) View.GONE else View.VISIBLE
            binding.photoPreview.visibility = if (group.isPhoto) View.VISIBLE else View.GONE
            if (group.isPhoto) showPhoto(player) else bindVideo(player)
        }
        if (!player.group.isPhoto) {
            updateEditActions(player.group.entry.locked, state.edit == null && state.confirmation == null)
            if (player.transport != rendered) renderTransport(player.transport)
        }
    }

    private fun updateEditActions(locked: Boolean, enabled: Boolean) {
        binding.btnSnapshot.isEnabled = enabled
        binding.btnPlayerLock.apply {
            text = if (locked) "解锁" else "锁定"
            contentDescription = if (locked) "已锁定，点击解锁录像" else "锁定录像，防止循环覆盖"
            isEnabled = enabled
            alpha = if (isEnabled) 1f else 0.4f
        }
        binding.btnPlayerDelete.apply {
            isEnabled = enabled && !locked
            alpha = if (isEnabled) 1f else 0.4f
            contentDescription = if (locked) "请先解锁再删除" else "删除"
        }
    }

    private fun bindVideo(player: PlaybackPlayer) {
        val session = player.session
        val view = binding.videoFront
        view.setOnPreparedListener { media ->
            if (bound !== session) return@setOnPreparedListener
            media.isLooping = false
            binding.totalTime.text = PlaybackTimeFormatter.formatDuration(media.duration)
            binding.seekBar.max = media.duration.coerceAtLeast(1)
            val position = player.resumePosition.coerceIn(0, binding.seekBar.max)
            if (position > 0) view.seekTo(position)
            binding.seekBar.progress = position
            binding.currentTime.text = PlaybackTimeFormatter.formatDuration(position)
            screen.prepared(session)
        }
        view.setOnCompletionListener { screen.completed(session) }
        view.setOnErrorListener { _, _, _ ->
            screen.failed(session)
            true
        }
        view.setVideoURI(Uri.fromFile(player.group.file))
    }

    private fun renderTransport(transport: Transport) {
        val view = binding.videoFront
        val playing = transport == Transport.PLAYING
        if (playing) {
            if (rendered == Transport.COMPLETED) view.seekTo(0)
            view.start()
            progress.start()
        } else {
            progress.stop()
            when (transport) {
                Transport.PAUSED -> view.pause()
                Transport.COMPLETED -> {
                    binding.seekBar.progress = binding.seekBar.max
                    binding.currentTime.text = binding.totalTime.text
                }
                Transport.FAILED -> {
                    view.stopPlayback()
                    binding.placeholderFront.visibility = View.VISIBLE
                    progress.reset()
                }
                else -> Unit
            }
        }
        rendered = transport
        binding.btnPlayPause.setImageResource(if (playing) R.drawable.player_ic_pause else R.drawable.player_ic_play)
        binding.btnPlayPause.contentDescription = if (playing) "暂停" else "播放"
    }

    private fun showPhoto(player: PlaybackPlayer) {
        cancelPreview = images.preview(player.group) { bitmap ->
            if (bound !== player.session) return@preview
            cancelPreview = null
            if (bitmap != null) binding.photoPreview.setImageBitmap(bitmap) else screen.failed(player.session)
        }
    }

    fun exitPlayerImmersive() = chrome.exitPlayerImmersive()

    fun stop() {
        val position = binding.videoFront.currentPosition.coerceAtLeast(0)
        release()
        screen.stop(position)
    }

    private fun release() {
        if (bound == null) return
        bound = null
        rendered = null
        cancelPreview?.invoke()
        cancelPreview = null
        progress.stop()
        progress.reset()
        binding.videoFront.apply {
            setOnPreparedListener(null)
            setOnCompletionListener(null)
            setOnErrorListener(null)
            stopPlayback()
            // Surface recreation must not reopen an abandoned path on its own.
            setVideoURI(null)
        }
        binding.photoPreview.setImageDrawable(null)
    }

    fun destroy() {
        chrome.destroy()
        binding.seekBar.setOnSeekBarChangeListener(null)
    }
}
