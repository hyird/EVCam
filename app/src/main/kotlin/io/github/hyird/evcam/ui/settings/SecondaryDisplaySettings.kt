package io.github.hyird.evcam.ui.settings

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.domain.settings.SettingsSnapshot.SecondaryDisplay
import io.github.hyird.evcam.platform.settings.BlindSpotSettings
import io.github.hyird.evcam.platform.settings.SettingsStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map

internal data class DisplayChoice(val id: Int, val width: Int, val height: Int)

internal data class SecondaryDisplayState(val config: SecondaryDisplay, val devices: List<DisplayChoice>) {
    val selected = devices.firstOrNull { it.id == config.displayId }
    val maxWidth = selected?.width ?: 1920
    val maxHeight = selected?.height ?: 1080

    fun toggle(latest: SecondaryDisplay, enabled: Boolean): SecondaryDisplay {
        val id = if (enabled && latest.displayId < 0) devices.firstOrNull()?.id ?: latest.displayId else latest.displayId
        return latest.copy(enabled = enabled, displayId = id)
    }

    fun adjust(latest: SecondaryDisplay, field: DisplayField, value: Int): SecondaryDisplay {
        if (!latest.enabled || latest.displayId != config.displayId) return latest
        return field.replace(latest, value.coerceIn(field.min, field.max(this)))
    }
}

internal enum class DisplayField(
    val label: String,
    val min: Int,
    val max: (SecondaryDisplayState) -> Int,
    val read: (SecondaryDisplay) -> Int,
    val replace: (SecondaryDisplay, Int) -> SecondaryDisplay,
) {
    X("位置 X", 0, SecondaryDisplayState::maxWidth, SecondaryDisplay::x, { current, value -> current.copy(x = value) }),
    Y("位置 Y", 0, SecondaryDisplayState::maxHeight, SecondaryDisplay::y, { current, value -> current.copy(y = value) }),
    WIDTH("宽度", 1, SecondaryDisplayState::maxWidth, SecondaryDisplay::width, { current, value -> current.copy(width = value) }),
    HEIGHT("高度", 1, SecondaryDisplayState::maxHeight, SecondaryDisplay::height, { current, value -> current.copy(height = value) }),
}

internal class SecondaryDisplaySettings(private val app: Context, snapshots: Flow<SettingsSnapshot.All>) {
    @OptIn(ExperimentalCoroutinesApi::class)
    val state = snapshots.map { it.blindSpot.enabled }.distinctUntilChanged().flatMapLatest { visible ->
        if (!visible) emptyFlow() else combine(
            snapshots.map { it.blindSpot.secondaryDisplay }.distinctUntilChanged(),
            displays(),
            ::SecondaryDisplayState,
        )
    }

    fun setEnabled(rendered: SecondaryDisplayState, enabled: Boolean) = update { rendered.toggle(it, enabled) }
    fun setDisplay(id: Int) = update { it.copy(displayId = id) }
    fun rotate(degrees: Int) = BlindSpotSettings.setSecondaryDisplayRotation(app, degrees)
    fun setBorder(enabled: Boolean) = BlindSpotSettings.setSecondaryDisplayBorderEnabled(app, enabled)
    fun adjust(rendered: SecondaryDisplayState, field: DisplayField, value: Int) = update {
        rendered.adjust(it, field, value)
    }

    private fun update(change: (SecondaryDisplay) -> SecondaryDisplay) {
        SettingsStore.update(app) { current ->
            val old = current.blindSpot.secondaryDisplay
            val next = change(old)
            if (old == next) current else current.copy(blindSpot = current.blindSpot.copy(secondaryDisplay = next))
        }
    }

    @Suppress("DEPRECATION")
    private fun displays() = callbackFlow<List<DisplayChoice>> {
        val manager = requireNotNull(app.getSystemService(DisplayManager::class.java))
        fun refresh() {
            trySend(manager.displays.mapNotNull { display ->
                if (display.displayId == Display.DEFAULT_DISPLAY) return@mapNotNull null
                val metrics = DisplayMetrics()
                display.getRealMetrics(metrics)
                if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return@mapNotNull null
                DisplayChoice(display.displayId, metrics.widthPixels, metrics.heightPixels)
            })
        }
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = refresh()
            override fun onDisplayRemoved(displayId: Int) = refresh()
            override fun onDisplayChanged(displayId: Int) = refresh()
        }
        manager.registerDisplayListener(listener, null)
        refresh()
        awaitClose { manager.unregisterDisplayListener(listener) }
    }.conflate().distinctUntilChanged()
}
