package io.github.hyird.evcam.ui.settings

import android.content.Context
import io.github.hyird.evcam.domain.camera.CAMERA_SLOT_COUNT
import io.github.hyird.evcam.domain.camera.CameraCommand.Side
import io.github.hyird.evcam.domain.settings.FisheyeParams
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.settings.FisheyeSettings
import io.github.hyird.evcam.platform.settings.SettingsStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal enum class LensGroup(val indices: IntRange) {
    PREVIEW(0 until CAMERA_SLOT_COUNT),
    BLIND_SPOT(2..3);

    fun side(index: Int): Side? {
        require(index in indices)
        return when (this) {
            PREVIEW -> null
            BLIND_SPOT -> if (index == indices.first) Side.LEFT else Side.RIGHT
        }
    }

    fun adjust(current: SettingsSnapshot.Fisheye, index: Int, field: LensField, value: Float): SettingsSnapshot.Fisheye {
        require(index in indices)
        return when (this) {
            PREVIEW -> current.withPreviewParam(index, field.replace(current.paramsForIndex(index), value))
            BLIND_SPOT -> current.withBlindSpotParam(index, field.replace(current.blindSpotParamsForIndex(index), value))
        }
    }
}

internal enum class LensField(
    val label: String,
    val min: Float,
    val max: Float,
    val read: (FisheyeParams) -> Float,
    val replace: (FisheyeParams, Float) -> FisheyeParams,
) {
    K1("k1", -1.20f, 1.50f, FisheyeParams::k1, { current, value -> current.copy(k1 = value) }),
    K2("k2", -0.80f, 0.80f, FisheyeParams::k2, { current, value -> current.copy(k2 = value) }),
    K3("k3", -0.80f, 0.80f, FisheyeParams::k3, { current, value -> current.copy(k3 = value) }),
    K4("k4", -0.80f, 0.80f, FisheyeParams::k4, { current, value -> current.copy(k4 = value) }),
    ZOOM("zoom", 0.80f, 2.00f, FisheyeParams::zoom, { current, value -> current.copy(zoom = value) }),
    CENTER_X("centerX", 0.35f, 0.65f, FisheyeParams::centerX, { current, value -> current.copy(centerX = value) }),
    CENTER_Y("centerY", 0.35f, 0.65f, FisheyeParams::centerY, { current, value -> current.copy(centerY = value) }),
}

internal class FisheyeSettingsController(
    private val app: Context,
    snapshots: Flow<SettingsSnapshot.All>,
    val group: LensGroup,
) {
    data class State(val enabled: Boolean, val lenses: List<FisheyeParams>)

    val state = snapshots.map { it.fisheye }.distinctUntilChanged().map {
        when (group) {
            LensGroup.PREVIEW -> State(it.enabled, it.params)
            LensGroup.BLIND_SPOT -> State(it.blindSpotEnabled, it.blindSpotParams)
        }
    }.distinctUntilChanged()

    fun setEnabled(enabled: Boolean) = when (group) {
        LensGroup.PREVIEW -> FisheyeSettings.setEnabled(app, enabled)
        LensGroup.BLIND_SPOT -> FisheyeSettings.setBlindSpotEnabled(app, enabled)
    }

    fun adjust(index: Int, field: LensField, value: Float) {
        SettingsStore.update(app) { it.copy(fisheye = group.adjust(it.fisheye, index, field, value)) }
    }

    fun reset(index: Int) {
        require(index in group.indices)
        SettingsStore.update(app) {
            val next = when (group) {
                LensGroup.PREVIEW -> it.fisheye.resetPreviewParam(index)
                LensGroup.BLIND_SPOT -> it.fisheye.resetBlindSpotParam(index)
            }
            it.copy(fisheye = next)
        }
    }

    fun resetAll() = when (group) {
        LensGroup.PREVIEW -> FisheyeSettings.resetAllParams(app)
        LensGroup.BLIND_SPOT -> FisheyeSettings.resetBlindSpotParams(app)
    }

    fun importAvm960() = when (group) {
        LensGroup.PREVIEW -> FisheyeSettings.applyAvm960Params(app)
        LensGroup.BLIND_SPOT -> FisheyeSettings.applyBlindSpotAvm960Params(app)
    }
}
