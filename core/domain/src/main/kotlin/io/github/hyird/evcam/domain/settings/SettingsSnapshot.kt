package io.github.hyird.evcam.domain.settings

object SettingsSnapshot {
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

    data class Fisheye(
        val enabled: Boolean,
        val params: List<FisheyeParams>,
        val blindSpotEnabled: Boolean,
        val blindSpotParams: List<FisheyeParams>,
    ) {
        fun paramsForIndex(index: Int): FisheyeParams =
            params.getOrElse(index) { FisheyeParams.defaultForIndex(index) }

        fun blindSpotParamsForIndex(index: Int): FisheyeParams =
            blindSpotParams.getOrElse(index) { FisheyeParams.avm960ForIndex(index) }
    }

    data class Avoidance(
        val behaviorMask: Int,
        val targets: List<String>,
    ) {
        val enabled: Boolean get() = behaviorMask != 0 && targets.isNotEmpty()
        val hideBlindSpot: Boolean get() = behaviorMask and AvoidanceBehaviors.HIDE_BLIND_SPOT != 0
        val exitForeground: Boolean get() = behaviorMask and AvoidanceBehaviors.EXIT_FOREGROUND != 0
        val stopRecording: Boolean get() = behaviorMask and AvoidanceBehaviors.STOP_RECORDING != 0
        fun behaviorLabels(): String = AvoidanceBehaviors.labels(behaviorMask)
    }

    data class BlindSpot(
        val enabled: Boolean,
        val turnSignalPropId: Int,
        val correctionEnabled: Boolean,
        val windowMode: String,
        val leftValue: Int,
        val rightValue: Int,
        val offValue: Int,
        val hideDelayMs: Long,
        val secondaryDisplay: SecondaryDisplay,
    )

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
        val enabled: Boolean,
        val buttonPropId: Int,
    )

    data class Startup(
        val autoStartOnBoot: Boolean,
        val autoStartRecording: Boolean,
    )
}
