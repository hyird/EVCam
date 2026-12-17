package io.github.hyird.evcam.domain.settings

import io.github.hyird.evcam.domain.camera.CAMERA_SLOT_COUNT

object SettingsSnapshot {
    const val MODEL_GALAXY_E5 = "galaxy_e5_2025"
    const val MODEL_XINGHAN_7 = "xinghan_7_2026"
    const val MODEL_GALAXY_A7 = "galaxy_a7_2025"
    const val MODEL_CUSTOM = "custom"

    const val WINDOW_MODE_SYSTEM_SMALL_WINDOW = "system_small_window"
    const val WINDOW_MODE_FLOATING_OVERLAY = "floating_overlay"

    const val DEFAULT_TURN_SIGNAL_PROP_ID = 557875254
    const val DEFAULT_BUTTON_PROP_ID = 557872183
    const val LEFT_TURN_VALUE = 1
    const val RIGHT_TURN_VALUE = 2
    const val OFF_TURN_VALUE = 0
    const val DEFAULT_HIDE_DELAY_SECONDS = 1
    const val MIN_HIDE_DELAY_SECONDS = 1
    const val MAX_HIDE_DELAY_SECONDS = 20
    const val DEFAULT_RESERVED_SPACE_GB = 3
    const val MAX_RESERVED_SPACE_GB = 1024

    val defaultCustomMapping = CameraMapping(front = "0", back = "1", left = "2", right = "3")
    val galaxyMapping = CameraMapping(front = "2", back = "1", left = "3", right = "0")
    val defaultVehicleModel = Vehicle(MODEL_GALAXY_A7, "银河A7(带智驾)", galaxyMapping)

    val vehicleModels = listOf(
        Vehicle(MODEL_GALAXY_E5, "银河E5", galaxyMapping),
        Vehicle(
            MODEL_XINGHAN_7,
            "26款星舰7",
            CameraMapping(front = "3", back = "2", left = "4", right = "1"),
            detectFourCameraLayout = true,
        ),
        defaultVehicleModel,
        Vehicle(MODEL_CUSTOM, "自定义", defaultCustomMapping),
    )

    val defaultAvoidanceTargetIds = listOf(
        "com.geely.avm_app.MainActivity",
        "com.geely.avm_app.AvmWindowActivity",
        "com.geely.parking.parking.ParkingActivity",
        "com.geely.parking.BlankHpaActivity",
    )

    val segmentMinuteOptions = listOf(1, 3, 5, 10)

    data class CameraMapping(
        val front: String,
        val back: String,
        val left: String,
        val right: String,
    )

    data class Vehicle(
        val id: String,
        val label: String,
        val mapping: CameraMapping,
        val detectFourCameraLayout: Boolean = false,
    ) {
        fun mappingFor(cameraIds: Array<out String>): CameraMapping =
            if (detectFourCameraLayout && cameraIds.size == 4 && mapping.left !in cameraIds) {
                mapping.copy(left = cameraIds.first())
            } else {
                mapping
            }
    }

    data class VehicleSelection(
        val modelId: String = MODEL_GALAXY_A7,
        val customMapping: CameraMapping = defaultCustomMapping,
    ) {
        fun resolve(): Vehicle {
            val base = vehicleModels.firstOrNull { it.id == modelId } ?: defaultVehicleModel
            return if (base.id == MODEL_CUSTOM) base.copy(mapping = customMapping) else base
        }
    }

    data class Recording(
        val resolutionWidth: Int = 0,
        val resolutionHeight: Int = 0,
        val segmentMinutes: Int = 1,
        val codec: RecordingCodec = RecordingCodec.AUTO,
    ) {
        val hasExplicitResolution: Boolean get() = resolutionWidth > 0 && resolutionHeight > 0
        val segmentDurationMs: Long get() = segmentMinutes * 60_000L
    }

    data class Storage(
        val location: String = "INTERNAL",
        val detectedUsbPath: String? = null,
        val customUsbPath: String? = null,
        val reservedGb: Int = DEFAULT_RESERVED_SPACE_GB,
    )

    data class Fisheye(
        val enabled: Boolean = false,
        val params: List<FisheyeParams> = List(CAMERA_SLOT_COUNT) { FisheyeParams.defaultForIndex(it) },
        val blindSpotEnabled: Boolean = false,
        val blindSpotParams: List<FisheyeParams> = List(CAMERA_SLOT_COUNT) { FisheyeParams.avm960ForIndex(it) },
    ) {
        fun paramsForIndex(index: Int): FisheyeParams =
            params.getOrElse(index) { FisheyeParams.defaultForIndex(index) }

        fun blindSpotParamsForIndex(index: Int): FisheyeParams =
            blindSpotParamsForIndexOrNull(index) ?: FisheyeParams.avm960ForIndex(index)

        private fun blindSpotParamsForIndexOrNull(index: Int): FisheyeParams? =
            blindSpotParams.getOrNull(index)

        fun withPreviewParam(index: Int, value: FisheyeParams): Fisheye =
            if (index !in 0 until CAMERA_SLOT_COUNT) this
            else copy(params = List(CAMERA_SLOT_COUNT) { i -> if (i == index) value.sanitized() else paramsForIndex(i) })

        fun withBlindSpotParam(index: Int, value: FisheyeParams): Fisheye =
            if (index !in 0 until CAMERA_SLOT_COUNT) this
            else copy(blindSpotParams = List(CAMERA_SLOT_COUNT) { i -> if (i == index) value.sanitized() else blindSpotParamsForIndex(i) })

        fun resetPreviewParam(index: Int): Fisheye =
            withPreviewParam(index, FisheyeParams.defaultForIndex(index))

        fun resetBlindSpotParam(index: Int): Fisheye =
            withBlindSpotParam(index, FisheyeParams.avm960ForIndex(index))

        fun resetPreviewParams(): Fisheye =
            copy(params = List(CAMERA_SLOT_COUNT) { FisheyeParams.defaultForIndex(it) })

        fun resetBlindSpotParams(): Fisheye =
            copy(blindSpotParams = List(CAMERA_SLOT_COUNT) { FisheyeParams.avm960ForIndex(it) })

        fun applyPreviewAvm960(): Fisheye =
            copy(params = List(CAMERA_SLOT_COUNT) { FisheyeParams.avm960ForIndex(it) })

        fun applyBlindSpotAvm960(): Fisheye =
            copy(blindSpotParams = List(CAMERA_SLOT_COUNT) { FisheyeParams.avm960ForIndex(it) })
    }

    data class Avoidance(
        val behaviorMask: Int = 0,
        val targets: List<String> = defaultAvoidanceTargetIds,
    ) {
        val enabled: Boolean get() = behaviorMask != 0 && targets.isNotEmpty()
        val hideBlindSpot: Boolean get() = behaviorMask and AvoidanceBehaviors.HIDE_BLIND_SPOT != 0
        val exitForeground: Boolean get() = behaviorMask and AvoidanceBehaviors.EXIT_FOREGROUND != 0
        val stopRecording: Boolean get() = behaviorMask and AvoidanceBehaviors.STOP_RECORDING != 0
        fun behaviorLabels(): String = AvoidanceBehaviors.labels(behaviorMask)
    }

    data class BlindSpot(
        val enabled: Boolean = false,
        val turnSignalPropId: Int = DEFAULT_TURN_SIGNAL_PROP_ID,
        val correctionEnabled: Boolean = false,
        val windowMode: String = WINDOW_MODE_SYSTEM_SMALL_WINDOW,
        val leftValue: Int = LEFT_TURN_VALUE,
        val rightValue: Int = RIGHT_TURN_VALUE,
        val offValue: Int = OFF_TURN_VALUE,
        val hideDelaySeconds: Int = DEFAULT_HIDE_DELAY_SECONDS,
        val leftCorrection: BlindSpotCorrection = BlindSpotCorrection(),
        val rightCorrection: BlindSpotCorrection = BlindSpotCorrection(),
        val leftOverlay: BlindSpotOverlay? = null,
        val rightOverlay: BlindSpotOverlay? = null,
        val secondaryDisplay: SecondaryDisplay = SecondaryDisplay(),
    ) {
        val hideDelayMs: Long get() = hideDelaySeconds.coerceIn(MIN_HIDE_DELAY_SECONDS, MAX_HIDE_DELAY_SECONDS) * 1_000L

        fun correctionFor(side: String): BlindSpotCorrection =
            if (side == "right") rightCorrection else leftCorrection

        fun previewCorrectionFor(side: String): BlindSpotCorrection =
            if (correctionEnabled) correctionFor(side) else BlindSpotCorrection()

        fun overlayFor(side: String): BlindSpotOverlay? =
            if (side == "right") rightOverlay else leftOverlay

        fun withCorrection(side: String, value: BlindSpotCorrection): BlindSpot =
            if (side == "right") copy(rightCorrection = value) else copy(leftCorrection = value)

        fun withOverlay(side: String, value: BlindSpotOverlay): BlindSpot =
            if (side == "right") copy(rightOverlay = value) else copy(leftOverlay = value)

        fun resetCorrection(side: String): BlindSpot =
            withCorrection(side, BlindSpotCorrection())

        fun resetAllCorrections(): BlindSpot =
            copy(leftCorrection = BlindSpotCorrection(), rightCorrection = BlindSpotCorrection())
    }

    data class SecondaryDisplay(
        val enabled: Boolean = false,
        val displayId: Int = -1,
        val rotation: Int = 0,
        val x: Int = 0,
        val y: Int = 0,
        val width: Int = 400,
        val height: Int = 300,
        val showBorder: Boolean = false,
    )

    data class BlindSpotOverlay(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
    )

    data class CustomKey(
        val enabled: Boolean = true,
        val buttonPropId: Int = DEFAULT_BUTTON_PROP_ID,
    )

    data class Startup(
        val autoStartOnBoot: Boolean = true,
        val autoStartRecording: Boolean = false,
        val autoOptimizeG2d: Boolean = false,
    )

    data class RuntimeFence(
        val manualExitActive: Boolean = false,
        val manualExitBoot: Int = -1,
        val manualExitGeneration: Long = 0L,
        val tripBoot: Int = -1,
        val tripRecordingWanted: Boolean? = null,
    )

    data class All(
        val startup: Startup = Startup(),
        val vehicle: VehicleSelection = VehicleSelection(),
        val recording: Recording = Recording(),
        val storage: Storage = Storage(),
        val customKey: CustomKey = CustomKey(),
        val avoidance: Avoidance = Avoidance(),
        val blindSpot: BlindSpot = BlindSpot(),
        val fisheye: Fisheye = Fisheye(),
        val runtime: RuntimeFence = RuntimeFence(),
    )

    private fun FisheyeParams.sanitized(): FisheyeParams = copy(
        zoom = zoom.coerceAtLeast(0.1f),
        fx = fx.coerceAtLeast(1f),
        fy = fy.coerceAtLeast(1f),
        sourceWidth = sourceWidth.coerceAtLeast(1f),
        sourceHeight = sourceHeight.coerceAtLeast(1f),
    )
}
