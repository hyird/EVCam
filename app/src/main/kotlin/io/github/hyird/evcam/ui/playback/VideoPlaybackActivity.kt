package io.github.hyird.evcam.ui.playback

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.hyird.evcam.R
import io.github.hyird.evcam.databinding.ActivityVideoPlaybackBinding
import io.github.hyird.evcam.ui.padForSystemBars
import io.github.hyird.evcam.ui.settings.SettingsActivity
import kotlinx.coroutines.launch

class VideoPlaybackActivity : AppCompatActivity() {
    private val screen = PlaybackScreen()
    private lateinit var binding: ActivityVideoPlaybackBinding
    private lateinit var adapter: VideoPlaybackAdapter
    private lateinit var content: PlaybackContentLoader
    private lateinit var images: PlaybackThumbnailLoader
    private lateinit var player: PlaybackPlayerController
    private var deleteDialog: AlertDialog? = null
    private var displayedRequest: DeleteConfirmation? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVideoPlaybackBinding.inflate(layoutInflater)
        binding.library.padForSystemBars()
        setContentView(binding.root)

        images = PlaybackThumbnailLoader(this, lifecycleScope)
        content = PlaybackContentLoader(this, lifecycleScope, screen)
        adapter = VideoPlaybackAdapter(screen::select, images::thumbnail)
        player = PlaybackPlayerController(this, lifecycleScope, binding, images, screen, content::submit)
        player.attach()
        binding.videoList.layoutManager = GridLayoutManager(this, 4).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int = adapter.getSpanSize(position)
            }
        }
        binding.videoList.adapter = adapter
        binding.swipeRefresh.setColorSchemeColors(ContextCompat.getColor(this, R.color.button_accent))
        binding.swipeRefresh.setProgressBackgroundColorSchemeColor(ContextCompat.getColor(this, R.color.page_background))
        binding.swipeRefresh.setOnRefreshListener(content::refresh)
        binding.tabNormalVideo.setOnClickListener { content.switchMode(PlaybackMode.NORMAL) }
        binding.tabPhoto.setOnClickListener { content.switchMode(PlaybackMode.PHOTO) }
        binding.btnHome.setOnClickListener { finish() }
        binding.btnRefresh.setOnClickListener { content.refresh() }
        binding.btnSetting.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!screen.back()) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                images.start()
                content.start()
                try {
                    var previous: PlaybackState? = null
                    screen.state.collect { state ->
                        if (previous?.mode != state.mode) updateTabs(state.mode)
                        if (previous?.rows !== state.rows || previous == null) {
                            if (state.rows == null) adapter.clear() else adapter.replaceAll(state.rows)
                            binding.emptyText.visibility = if (state.rows?.items?.isEmpty() == true) View.VISIBLE else View.GONE
                        }
                        binding.swipeRefresh.isRefreshing = state.refreshing && state.player == null
                        player.render(state)
                        renderConfirmation(state.confirmation)
                        state.notice?.let {
                            Toast.makeText(this@VideoPlaybackActivity, it.text, Toast.LENGTH_SHORT).show()
                            screen.shown(it)
                        }
                        previous = state
                    }
                } finally {
                    content.stop()
                    images.stop()
                    player.stop()
                    renderConfirmation(null)
                }
            }
        }
    }

    override fun onPause() {
        screen.pause()
        player.exitPlayerImmersive()
        super.onPause()
    }

    override fun onDestroy() {
        binding.videoList.adapter = null
        images.close()
        player.destroy()
        super.onDestroy()
    }

    override fun finish() {
        player.exitPlayerImmersive()
        super.finish()
    }

    private fun renderConfirmation(request: DeleteConfirmation?) {
        if (displayedRequest === request) return
        displayedRequest = request
        deleteDialog?.dismiss()
        deleteDialog = if (request == null) null else MaterialAlertDialogBuilder(this)
            .setTitle("删除视频")
            .setMessage("确定删除当前视频？删除后无法恢复。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ -> content.submit(screen.confirmDelete(request)) }
            .setOnDismissListener { screen.cancelDelete(request) }
            .show()
    }

    private fun updateTabs(mode: PlaybackMode) {
        val selectedBg = R.drawable.playback_tab_checked_bg
        val accent = ContextCompat.getColor(this, R.color.playback_accent)
        val normal = ContextCompat.getColor(this, R.color.text_secondary)
        val video = mode == PlaybackMode.NORMAL
        binding.tabNormalVideo.setBackgroundResource(if (video) selectedBg else 0)
        binding.tabPhoto.setBackgroundResource(if (video) 0 else selectedBg)
        binding.tabNormalVideo.getChildAt(0)?.visibility = if (video) View.VISIBLE else View.INVISIBLE
        binding.toolbarTitle.setTextColor(if (video) accent else normal)
        binding.tabPhotoText.setTextColor(if (video) normal else accent)
        binding.emptyText.text = if (video) "暂无循环录像" else "暂无图片"
    }
}
