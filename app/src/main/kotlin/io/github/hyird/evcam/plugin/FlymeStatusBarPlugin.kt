package io.github.hyird.evcam.plugin

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.IBinder
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.text.TextUtils
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.RelativeLayout
import com.flyme.auto.plugin.systemui.StatusBarPlugin
import com.flyme.plugin.annotations.Requires
import io.github.hyird.evcam.R
import io.github.hyird.evcam.databinding.LayoutStatusBarPluginBinding
import io.github.hyird.evcam.plugin.StatusBarContract.APP_PACKAGE
import kotlinx.coroutines.Dispatchers
import java.lang.ref.WeakReference

@Requires(target = StatusBarPlugin::class, version = StatusBarPlugin.VERSION)
class FlymeStatusBarPlugin : Service(), StatusBarPlugin, View.OnClickListener, View.OnAttachStateChangeListener {
    private var sysuiContext: Context? = null
    private var pluginContext: Context? = null
    private var callback: StatusBarPlugin.DialogCallback? = null
    private val contextResolver = StatusBarContextResolver(APP_PACKAGE, TAG)
    private val userActions = StatusBarUserActionDispatcher(TAG)
    private val feed = StatusBarFeed(Dispatchers.Main, SystemClock::elapsedRealtimeNanos)
    private var dialog: LayoutStatusBarPluginBinding? = null
    private var cachedView: WeakReference<View>? = null
    private var cardNightMode = Configuration.UI_MODE_NIGHT_UNDEFINED
    private var destroyed = false

    override fun onCreate(sysuiContext: Context, pluginContext: Context) {
        this.sysuiContext = sysuiContext
        this.pluginContext = contextResolver.resourceContext(pluginContext, sysuiContext)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        destroyed = true
        releaseView()
        callback = null
        feed.close()
        pluginContext = null
        sysuiContext = null
        super<Service>.onDestroy()
    }

    override fun setDialogCallback(callback: StatusBarPlugin.DialogCallback?) {
        if (!destroyed) this.callback = callback
    }

    override fun getID(): Int = StatusBarContract.PLUGIN_ID

    override fun getVersion(): Int = StatusBarPlugin.VERSION

    override fun getDialogTitle(): String? = null

    override fun getDialogWidth(): Int =
        resourceContext().resources.getDimensionPixelSize(R.dimen.status_bar_plugin_width)

    override fun getDialogHeight(): Int = ViewGroup.LayoutParams.WRAP_CONTENT

    override fun getDialogView(): View {
        releaseView()
        val context = resourceContext()
        val root = LayoutInflater.from(context).inflate(R.layout.layout_status_bar_plugin, null, false)
        cardNightMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (!destroyed) {
            cachedView = WeakReference(root)
            root.addOnAttachStateChangeListener(this)
        }
        return root
    }

    private fun releaseView() {
        cachedView?.get()?.removeOnAttachStateChangeListener(this)
        cachedView = null
        onDialogDismissed()
    }

    override fun onViewAttachedToWindow(view: View) {
        if (view === cachedView?.get()) onDialogShowed()
    }

    override fun onViewDetachedFromWindow(view: View) {
        if (view === cachedView?.get()) onDialogDismissed()
    }

    override fun onDialogShowed() {
        // Flyme may preinflate or reuse a dialog. Only a visible view needs update or expiry jobs.
        if (dialog != null) return
        val binding = LayoutStatusBarPluginBinding.bind(cachedView?.get() ?: return)
        dialog = binding
        val text = binding.tvStatusBarRecordingState
        text.isSingleLine = true
        text.ellipsize = TextUtils.TruncateAt.END
        (text.layoutParams as RelativeLayout.LayoutParams).addRule(RelativeLayout.START_OF, binding.switchStatusBarRecording.id)
        binding.headerStatusBarRecording.setOnClickListener(this)
        binding.switchStatusBarRecording.setOnClickListener(this)
        binding.btnStatusBarOpen.setOnClickListener(this)
        feed.observe(::render)
    }

    override fun onDialogDismissed() {
        feed.observe(null)
        dialog?.run {
            headerStatusBarRecording.setOnClickListener(null)
            switchStatusBarRecording.setOnClickListener(null)
            btnStatusBarOpen.setOnClickListener(null)
        }
        dialog = null
    }

    override fun onStatusIconPosted(sbn: StatusBarNotification) {
        feed.accept(StatusBarContract.read(sbn) ?: return)
    }

    // SystemUI 可能跨日夜模式复用已经加载的卡片，旧 TextView 不会重新解析颜色资源。
    private fun updateCardColors(binding: LayoutStatusBarPluginBinding) {
        val mode = hostContext().resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (mode == cardNightMode || mode == Configuration.UI_MODE_NIGHT_UNDEFINED) return
        val colors = binding.root.context.createConfigurationContext(Configuration().apply { uiMode = mode })
        val text = colors.getColor(R.color.status_bar_text)
        binding.tvStatusBarRecordingLabel.setTextColor(text)
        binding.tvStatusBarRecordingState.setTextColor(colors.getColor(R.color.status_bar_summary))
        binding.statusBarDivider.setBackgroundColor(colors.getColor(R.color.status_bar_divider))
        binding.btnStatusBarOpen.setTextColor(text)
        binding.btnStatusBarOpen.background = colors.getDrawable(R.drawable.status_bar_button_bg)
        cardNightMode = mode
    }

    private fun render(state: StatusBarSnapshot?) {
        val binding = dialog ?: return
        updateCardColors(binding)
        val recording = state?.recording == true
        val action = when {
            state?.wanted != true -> "开始录制"
            recording -> "停止录制"
            else -> "取消录制"
        }
        binding.switchStatusBarRecording.isChecked = recording
        binding.switchStatusBarRecording.contentDescription = action
        val label = when {
            state == null -> "未录制"
            state.notice.isBlank() -> state.summary
            else -> "${state.summary} · ${state.notice}"
        }
        val text = binding.tvStatusBarRecordingState
        if (text.text != label) text.text = label
    }

    override fun onClick(view: View) {
        val binding = dialog ?: return
        when (view) {
            binding.headerStatusBarRecording, binding.switchStatusBarRecording -> toggleRecording()
            binding.btnStatusBarOpen -> openMainActivity()
        }
    }

    private fun toggleRecording() {
        val intent = Intent(StatusBarPluginReceiver.ACTION_TOGGLE_RECORDING)
            .setComponent(ComponentName(APP_PACKAGE, "io.github.hyird.evcam.plugin.StatusBarPluginReceiver"))
        try {
            userActions.sendBroadcast(hostContext(), intent)
        } catch (error: RuntimeException) {
            Log.e(TAG, "send plugin command failed", error)
        }
    }

    private fun openMainActivity() {
        val intent = Intent()
            .setComponent(ComponentName(APP_PACKAGE, "io.github.hyird.evcam.ui.main.MainActivity"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        try {
            userActions.startActivity(hostContext(), intent)
            callback?.dismissDialog()
        } catch (error: RuntimeException) {
            Log.e(TAG, "open main activity failed", error)
        }
    }

    private fun resourceContext(): Context = pluginContext
        ?: contextResolver.resourceContext(null, contextResolver.hostContextOrNull(sysuiContext))
        ?: hostContext()

    private fun hostContext(): Context = contextResolver.hostContextOrNull(sysuiContext) ?: this

    private companion object { const val TAG = "FlymeStatusBarPlugin" }
}
