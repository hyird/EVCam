package io.github.hyird.evcam.ui.settings

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withStarted
import io.github.hyird.evcam.R
import io.github.hyird.evcam.domain.camera.CameraCommand.Side
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.service.CameraServiceCommands
import io.github.hyird.evcam.ui.padForSystemBars
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus

class SettingsActivity : AppCompatActivity() {
    private lateinit var root: FrameLayout
    private val cards by lazy { SettingsCardFactory(this) }
    internal val settings by viewModels<SettingsViewModel>()
    private val generalSection by lazy { GeneralSettingsSection(this, cards) }
    private var showingPermissionPage = false
    private var fisheyeRequested = false
    private var blindSpotRequested = false
    private lateinit var pageScope: CoroutineScope
    internal lateinit var homeScope: CoroutineScope
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(this)
        root = FrameLayout(this).apply {
            padForSystemBars()
            setBackgroundColor(ContextCompat.getColor(this@SettingsActivity, R.color.settings_page_background))
        }
        setContentView(root)
        showPage(permissions = savedInstanceState?.getBoolean(PERMISSIONS) == true)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (showingPermissionPage) showPage(permissions = false) else closeSettings()
            }
        })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(PERMISSIONS, showingPermissionPage)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        leavePage()
        super.onDestroy()
    }

    /** A binding belongs to this page, even if another page replaces it while still STARTED. */
    internal fun <T> bind(states: Flow<T>, render: suspend (T) -> Unit) {
        pageScope.launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { states.collect { render(it) } }
        }
    }

    internal fun previewCamera(index: Int) {
        fisheyeRequested = true
        CameraServiceCommands.showFisheyePreview(this, index)
    }

    internal fun previewBlindSpot(side: Side) {
        blindSpotRequested = true
        CameraServiceCommands.showBlindSpotPreview(this, side.position)
    }

    private fun leavePage() {
        if (::pageScope.isInitialized) pageScope.cancel()
        // The system small window can itself stop this Activity. Release on page exit, not onStop.
        if (fisheyeRequested) CameraServiceCommands.hideFisheyePreview(this)
        if (blindSpotRequested) CameraServiceCommands.hideBlindSpotPreview(this)
        fisheyeRequested = false
        blindSpotRequested = false
    }

    private fun closeSettings() {
        leavePage()
        finish()
    }

    private fun showPage(permissions: Boolean) {
        leavePage()
        root.removeAllViews()
        showingPermissionPage = permissions
        pageScope = lifecycleScope + SupervisorJob(lifecycleScope.coroutineContext.job)
        if (!permissions) homeScope = pageScope
        pageScope.launch {
            settings.awaitReady()
            lifecycle.withStarted {
                val page = if (permissions) {
                    createPage("权限设置", { showPage(permissions = false) }, PermissionSettingsSection(this@SettingsActivity, cards).create())
                } else {
                    createPage("设置", ::closeSettings, createHomeContent())
                }
                root.addView(page, cards.fullScreenParams())
            }
        }
    }

    private fun createPage(title: String, onBackClick: () -> Unit, contentView: View): View {
        val page = FrameLayout(this).apply {
            background = ContextCompat.getDrawable(this@SettingsActivity, R.drawable.settings_page_bg)
            clipChildren = false
            clipToPadding = false
        }
        page.addView(createDecorLayer())

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipToPadding = false
            setPadding(0, dp(20), 0, dp(24))
        }
        page.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
            leftMargin = pageHorizontalMargin()
            rightMargin = pageHorizontalMargin()
        })

        column.addView(cards.header(title, onBackClick))
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(0, 0, 0, dp(32))
            addView(contentView)
        }
        column.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = dp(8)
        })
        return page
    }

    private fun createHomeContent(): View {
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(generalSection.versionCard())
        content.addView(generalSection.keepAliveStatusCard())
        content.addView(generalSection.vehicleModelCard())
        content.addView(cards.entryCard(
            title = "权限设置",
            subtitle = "ADB 一键获取、系统白名单、电池优化、悬浮窗、无障碍等",
            buttonText = "进入 →",
            onClick = { showPage(permissions = true) }
        ))
        content.addView(generalSection.logExportCard())
        content.addView(generalSection.startupSwitchCard())
        content.addView(generalSection.recordingSwitchCard())
        val signalSection = SignalSettingsSection(this, cards)
        content.addView(RecordingSettingsSection(this, cards).create())
        content.addView(StorageSettingsSection(this, cards).create())
        content.addView(signalSection.customKeyCard())
        content.addView(AvoidanceSettingsSection(this, cards).create())
        content.addView(FisheyeSettingsSection(this, cards).create())
        content.addView(signalSection.blindSpotCard())
        return content
    }

    private companion object {
        const val PERMISSIONS = "settings.permissions"
    }

    private fun dp(value: Int): Int = cards.dp(value)

    private fun pageHorizontalMargin(): Int = dp(80)

    private fun createDecorLayer(): View = FrameLayout(this).apply {
        layoutParams = FrameLayout.LayoutParams(dp(560), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END)
        clipChildren = false
        clipToPadding = false

        addView(View(context).apply {
            background = circleDrawable(ContextCompat.getColor(this@SettingsActivity, R.color.settings_decor_primary))
        }, FrameLayout.LayoutParams(dp(420), dp(420)).apply {
            gravity = Gravity.END or Gravity.TOP
            topMargin = dp(-60)
            rightMargin = dp(-120)
        })

        addView(View(context).apply {
            background = circleDrawable(ContextCompat.getColor(this@SettingsActivity, R.color.settings_decor_secondary))
        }, FrameLayout.LayoutParams(dp(260), dp(260)).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            rightMargin = dp(24)
        })

        addView(View(context).apply {
            background = ContextCompat.getDrawable(this@SettingsActivity, R.drawable.settings_right_decor_bg)
            rotation = -16f
            alpha = 0.55f
            translationX = dp(44).toFloat()
            translationY = dp(220).toFloat()
        }, FrameLayout.LayoutParams(dp(280), dp(110)).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            rightMargin = dp(12)
        })
    }

    private fun circleDrawable(color: Int) = android.graphics.drawable.GradientDrawable().apply {
        shape = android.graphics.drawable.GradientDrawable.OVAL
        setColor(color)
    }
}
