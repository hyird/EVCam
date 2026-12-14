package io.github.hyird.evcam.ui.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.hyird.evcam.R
import io.github.hyird.evcam.databinding.ActivityVideoPlaybackBinding
import io.github.hyird.evcam.media.playback.PlaybackCacheEvents
import io.github.hyird.evcam.ui.settings.SettingsActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.File

class VideoPlaybackActivity : AppCompatActivity() {
    private val playbackScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var binding: ActivityVideoPlaybackBinding
    private lateinit var adapter: VideoPlaybackAdapter
    private lateinit var contentLoader: PlaybackContentLoader
    private lateinit var playerController: PlaybackPlayerController
    private var playbackMode = PlaybackMode.NORMAL
    private var playbackCacheReceiverRegistered = false
    private var deleteDialog: AlertDialog? = null

    private val playbackCacheReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != PlaybackCacheEvents.ACTION_CHANGED) return
            val photo = intent.getStringExtra(PlaybackCacheEvents.EXTRA_REASON) == PlaybackCacheEvents.SNAPSHOT
            if (photo == (playbackMode == PlaybackMode.PHOTO)) contentLoader.cacheChanged()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVideoPlaybackBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = VideoPlaybackAdapter(
            onItemClick = { playerController.play(it) },
            onThumbnailNeeded = { group, display -> contentLoader.images.thumbnail(group, display) },
        )
        contentLoader = PlaybackContentLoader(
            context = this,
            scope = playbackScope,
            adapter = adapter,
            playbackMode = { playbackMode },
            onGroupsLoaded = ::handleGroupsLoaded,
        )
        playerController = PlaybackPlayerController(
            activity = this,
            scope = playbackScope,
            binding = binding,
            images = contentLoader.images,
            onSnapshotRequested = ::saveSnapshot,
            onLockRequested = ::toggleCurrentLock,
            onDeleteRequested = ::confirmDeleteCurrentVideo,
        )
        playerController.attach()

        binding.videoList.layoutManager = GridLayoutManager(this, 4).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int = adapter.getSpanSize(position)
            }
        }
        binding.videoList.adapter = adapter
        binding.swipeRefresh.setColorSchemeColors(ContextCompat.getColor(this, R.color.button_accent))
        binding.swipeRefresh.setProgressBackgroundColorSchemeColor(ContextCompat.getColor(this, R.color.page_background))
        binding.swipeRefresh.setOnRefreshListener { refreshVideos() }
        binding.tabNormalVideo.setOnClickListener { switchMode(PlaybackMode.NORMAL) }
        binding.tabPhoto.setOnClickListener { switchMode(PlaybackMode.PHOTO) }
        binding.btnHome.setOnClickListener { finish() }
        binding.btnRefresh.setOnClickListener { refreshVideos() }
        binding.btnSetting.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (playerController.showingPlayer) {
                    playerController.showListMode(stopPlayback = true)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        updateTabs()
    }

    override fun onDestroy() {
        playbackScope.cancel()
        deleteDialog?.dismiss()
        binding.videoList.adapter = null
        contentLoader.shutdown()
        playerController.destroy()
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        registerPlaybackCacheReceiver()
        contentLoader.start()
    }

    override fun onStop() {
        unregisterPlaybackCacheReceiver()
        contentLoader.stop()
        super.onStop()
    }

    override fun onPause() {
        playerController.pauseForLifecycle()
        super.onPause()
    }

    override fun finish() {
        playerController.exitPlayerImmersive()
        super.finish()
    }

    private fun refreshVideos() {
        playerController.showListMode(stopPlayback = true)
        binding.swipeRefresh.isRefreshing = true
        playerController.clearSelection()
        contentLoader.loadVideos(refresh = true)
    }

    private fun registerPlaybackCacheReceiver() {
        if (playbackCacheReceiverRegistered) return
        ContextCompat.registerReceiver(
            this,
            playbackCacheReceiver,
            IntentFilter(PlaybackCacheEvents.ACTION_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        playbackCacheReceiverRegistered = true
    }

    private fun unregisterPlaybackCacheReceiver() {
        if (!playbackCacheReceiverRegistered) return
        unregisterReceiver(playbackCacheReceiver)
        playbackCacheReceiverRegistered = false
    }

    private fun loadVideos() {
        adapter.clear()
        binding.emptyText.visibility = View.GONE
        contentLoader.loadVideos()
    }

    private fun handleGroupsLoaded(groups: PlaybackRows?) {
        binding.swipeRefresh.isRefreshing = false
        if (groups == null) {
            Toast.makeText(this, "读取失败，请稍后重试", Toast.LENGTH_SHORT).show()
            return
        }
        val empty = groups.items.isEmpty()
        binding.emptyText.visibility = if (empty) View.VISIBLE else View.GONE
        if (empty && !playerController.showingPlayer) playerController.stopCurrentPlaybackUi()
        val current = playerController.currentVideo ?: return
        groups.entries.firstOrNull { it.path == current.path }?.let { playerController.updateLock(current, it.locked) }
    }

    private fun toggleCurrentLock() {
        val current = playerController.currentVideo ?: return
        val lock = !playerController.currentLocked
        playerController.editing = true
        contentLoader.setLocked(current, lock) { success ->
            if (success) {
                playerController.updateLock(current, lock)
                contentLoader.cacheChanged()
            } else if (playbackMode == PlaybackMode.NORMAL) {
                contentLoader.loadVideos(refresh = true)
            }
            playerController.editing = false
            val message = when {
                !success -> if (lock) "锁定失败，请检查存储设备" else "解锁失败，请检查存储设备"
                lock -> "已锁定，循环录像不会覆盖此视频"
                else -> "已解锁，此视频可被循环覆盖"
            }
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDeleteCurrentVideo() {
        val current = playerController.currentVideo
        if (current == null) {
            Toast.makeText(this, "无可删除的视频", Toast.LENGTH_SHORT).show()
            return
        }
        playerController.pausePlayback()
        deleteDialog = MaterialAlertDialogBuilder(this)
            .setTitle("删除视频")
            .setMessage("确定删除当前视频？删除后无法恢复。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ -> deleteCurrentVideo(current) }
            .setOnDismissListener { deleteDialog = null }
            .show()
    }

    private fun deleteCurrentVideo(file: File) {
        playerController.editing = true
        contentLoader.delete(file) { success ->
            playerController.editing = false
            Toast.makeText(this, if (success) "已删除" else "删除失败", Toast.LENGTH_SHORT).show()
            if (success && file == playerController.currentVideo) {
                playerController.clearSelection()
                playerController.showListMode(stopPlayback = true)
            }
            if (success) contentLoader.cacheChanged() else contentLoader.loadVideos(refresh = true)
        }
    }

    private fun switchMode(mode: PlaybackMode) {
        if (playbackMode == mode) return
        playbackMode = mode
        updateTabs()
        playerController.showListMode(stopPlayback = true)
        playerController.clearSelection()
        loadVideos()
    }

    private fun updateTabs() {
        val selectedBg = R.drawable.playback_tab_checked_bg
        val accent = ContextCompat.getColor(this, R.color.playback_accent)
        val normal = ContextCompat.getColor(this, R.color.text_secondary)

        binding.tabNormalVideo.setBackgroundResource(if (playbackMode == PlaybackMode.NORMAL) selectedBg else 0)
        binding.tabPhoto.setBackgroundResource(if (playbackMode == PlaybackMode.PHOTO) selectedBg else 0)
        binding.tabNormalVideo.getChildAt(0)?.visibility = if (playbackMode == PlaybackMode.NORMAL) View.VISIBLE else View.INVISIBLE
        binding.toolbarTitle.setTextColor(if (playbackMode == PlaybackMode.NORMAL) accent else normal)
        binding.tabPhotoText.setTextColor(if (playbackMode == PlaybackMode.PHOTO) accent else normal)
        binding.emptyText.text = when (playbackMode) {
            PlaybackMode.NORMAL -> "暂无循环录像"
            PlaybackMode.PHOTO -> "暂无图片"
        }
    }

    private fun saveSnapshot() {
        val video = playerController.currentVideo ?: return
        binding.btnSnapshot.isEnabled = false
        contentLoader.saveSnapshot(video, binding.videoFront.currentPosition) { success ->
            binding.btnSnapshot.isEnabled = true
            Toast.makeText(this, if (success) "截图已保存到图片" else "截图失败", Toast.LENGTH_SHORT).show()
            if (success && playbackMode == PlaybackMode.PHOTO) contentLoader.cacheChanged()
        }
    }
}
