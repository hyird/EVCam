package io.github.hyird.evcam.ui.settings

import android.app.Application
import android.util.Size
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.hyird.evcam.domain.camera.CameraCommand.Side
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.domain.settings.RecordingCodec
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.media.camera.CameraDeviceCapabilities
import io.github.hyird.evcam.platform.settings.AvoidanceSettings
import io.github.hyird.evcam.platform.settings.BlindSpotSettings
import io.github.hyird.evcam.platform.settings.CustomKeySettings
import io.github.hyird.evcam.platform.settings.RecordingConfig
import io.github.hyird.evcam.platform.settings.RecordingSettings
import io.github.hyird.evcam.platform.settings.SettingsRepository
import io.github.hyird.evcam.platform.settings.SettingsStore
import io.github.hyird.evcam.platform.settings.StartupSettings
import io.github.hyird.evcam.platform.settings.StorageCleanupSettings
import io.github.hyird.evcam.platform.settings.VehicleModelSettings
import io.github.hyird.evcam.platform.storage.StoragePathHelper
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

internal class SettingsViewModel(private val app: Application) : AndroidViewModel(app) {
    // A cold store read may touch disk. Only the store owns mutable settings, including during rotation.
    private val store = viewModelScope.async {
        SettingsStore.initialize(app)
        SettingsRepository.flow(app)
    }
    private val snapshots = flow { emitAll(store.await()) }
    val persistence = flow {
        awaitReady()
        emitAll(SettingsStore.persistence(app))
    }

    suspend fun awaitReady() {
        store.await()
    }

    private fun <T> section(read: (SettingsSnapshot.All) -> T) = snapshots.map { read(it) }.distinctUntilChanged()

    val vehicle = section { it.vehicle }
    val startup = section { it.startup }
    val storage = section { it.storage }
    val avoidance = section { it.avoidance }
    val recording = recordingOptions(snapshots, load = { model ->
        CameraDeviceCapabilities.loadSupportedSizes(app, model)
    }) { settings, sizes ->
        val config = RecordingSettings.resolveConfig(settings, sizes)
        RecordingOptions(config, if (config.size in sizes) sizes else listOf(config.size) + sizes)
    }
    val customKey = section { it.customKey }.map { Signal(it.enabled, it.buttonPropId) }
    private val blindSpot = section { it.blindSpot }
    val turnSignal = blindSpot.map { Signal(it.enabled, it.turnSignalPropId) }.distinctUntilChanged()
    val hideDelay = section { it.blindSpot.hideDelaySeconds }
    val correction = blindSpot.map {
        Correction(it.correctionEnabled, it.windowMode, it.leftCorrection, it.rightCorrection)
    }.distinctUntilChanged()
    val secondary = SecondaryDisplaySettings(app, snapshots)
    val previewLenses = FisheyeSettingsController(app, snapshots, LensGroup.PREVIEW)
    val blindSpotLenses = FisheyeSettingsController(app, snapshots, LensGroup.BLIND_SPOT)

    fun setModelId(id: String) = VehicleModelSettings.setModelId(app, id)
    fun setCustomMapping(mapping: SettingsSnapshot.CameraMapping) = VehicleModelSettings.setCustomMapping(app, mapping)
    fun setAutoStartOnBoot(enabled: Boolean) = StartupSettings.setAutoStartOnBoot(app, enabled)
    fun setAutoStartRecording(enabled: Boolean) = StartupSettings.setAutoStartRecording(app, enabled)
    fun setAutoOptimizeG2d(enabled: Boolean) = StartupSettings.setAutoOptimizeG2d(app, enabled)
    fun setReservedSpaceGb(value: Int) = StorageCleanupSettings.setReservedSpaceGb(app, value)
    fun setLocation(location: StoragePathHelper.StorageLocation) = StoragePathHelper.saveLocation(app, location)
    fun setResolution(size: Size) = RecordingSettings.setResolution(app, size)
    fun setCodec(codec: RecordingCodec) = RecordingSettings.setCodec(app, codec)
    fun setSegmentMinutes(minutes: Int) = RecordingSettings.setSegmentMinutes(app, minutes)
    fun setBehavior(behavior: Int, enabled: Boolean) = AvoidanceSettings.setBehaviorEnabled(app, behavior, enabled)
    fun setTarget(target: AvoidanceSettings.AvoidanceTarget, enabled: Boolean) =
        AvoidanceSettings.setTargetEnabled(app, target, enabled)

    fun setCustomKey(enabled: Boolean, propId: Int) = CustomKeySettings.configure(app, enabled, propId)
    fun setTurnSignal(enabled: Boolean, propId: Int) = BlindSpotSettings.configureSignal(app, enabled, propId)
    fun setHideDelay(seconds: Int) = BlindSpotSettings.setHideDelaySeconds(app, seconds)
    fun setWindowMode(mode: String) = BlindSpotSettings.setWindowMode(app, mode)
    fun setCorrectionEnabled(enabled: Boolean) = BlindSpotSettings.setCorrectionEnabled(app, enabled)

    fun adjust(side: Side, field: CorrectionField, value: Float) {
        BlindSpotSettings.updateCorrection(app, side.position) { field.replace(it, value) }
    }

    fun mirror(side: Side, horizontal: Boolean, enabled: Boolean) {
        BlindSpotSettings.updateCorrection(app, side.position) {
            if (horizontal) it.copy(mirrorH = enabled) else it.copy(mirrorV = enabled)
        }
    }

    fun resetCorrection(side: Side? = null) {
        SettingsStore.update(app) {
            val next = if (side == null) it.blindSpot.resetAllCorrections() else it.blindSpot.resetCorrection(side.position)
            it.copy(blindSpot = next)
        }
    }
}

internal data class Signal(val enabled: Boolean, val propId: Int)
internal data class Correction(
    val enabled: Boolean,
    val windowMode: String,
    val left: BlindSpotCorrection,
    val right: BlindSpotCorrection,
)

internal enum class CorrectionField(
    val label: String,
    val min: Float,
    val max: Float,
    val read: (BlindSpotCorrection) -> Float,
    val replace: (BlindSpotCorrection, Float) -> BlindSpotCorrection,
) {
    SCALE_X("缩放X", BlindSpotSettings.MIN_CORRECTION_SCALE, BlindSpotSettings.MAX_CORRECTION_SCALE,
        BlindSpotCorrection::scaleX, { current, value -> current.copy(scaleX = value) }),
    SCALE_Y("缩放Y", BlindSpotSettings.MIN_CORRECTION_SCALE, BlindSpotSettings.MAX_CORRECTION_SCALE,
        BlindSpotCorrection::scaleY, { current, value -> current.copy(scaleY = value) }),
    TRANSLATE_X("平移X", BlindSpotSettings.MIN_CORRECTION_TRANSLATE, BlindSpotSettings.MAX_CORRECTION_TRANSLATE,
        BlindSpotCorrection::translateX, { current, value -> current.copy(translateX = value) }),
    TRANSLATE_Y("平移Y", BlindSpotSettings.MIN_CORRECTION_TRANSLATE, BlindSpotSettings.MAX_CORRECTION_TRANSLATE,
        BlindSpotCorrection::translateY, { current, value -> current.copy(translateY = value) }),
    ROTATION("旋转", BlindSpotSettings.MIN_CORRECTION_ROTATION, BlindSpotSettings.MAX_CORRECTION_ROTATION,
        BlindSpotCorrection::rotation, { current, value -> current.copy(rotation = value) }),
}

internal data class RecordingOptions(val config: RecordingConfig, val sizes: List<Size>)

/** Only a vehicle change invalidates HAL capabilities. Recording edits during a query must survive it. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun <T, R : Any> recordingOptions(
    snapshots: Flow<SettingsSnapshot.All>,
    load: suspend (SettingsSnapshot.Vehicle) -> T,
    resolve: (SettingsSnapshot.Recording, T) -> R,
): Flow<R?> = snapshots.map { it.vehicle }.distinctUntilChanged().flatMapLatest { selection ->
    flow<R?> {
        emit(null)
        val supported = load(selection.resolve())
        currentCoroutineContext().ensureActive()
        emitAll(snapshots.filter { it.vehicle == selection }.map { it.recording }.distinctUntilChanged()
            .map { resolve(it, supported) })
    }
}.buffer(0)
