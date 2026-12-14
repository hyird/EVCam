package io.github.hyird.evcam.domain.camera

import io.github.hyird.evcam.domain.settings.SettingsCategory

/** Private, explicit service commands. Broadcast actions are translated by the Android adapter. */
sealed class CameraCommand(val action: String, val argument: String? = null) {
    data object ToggleRecording : CameraCommand("camera.toggle-recording")
    data object HideFisheye : CameraCommand("camera.hide-fisheye")
    data object HideBlindSpot : CameraCommand("camera.hide-blind-spot")
    data class SettingsChanged(val category: SettingsCategory) : CameraCommand(SETTINGS, category.name)
    data class ShowFisheye(val index: Int) : CameraCommand(FISHEYE, index.toString()) {
        init { require(index in 0 until CAMERA_SLOT_COUNT) }
    }
    data class ShowBlindSpot(val side: Side) : CameraCommand(BLIND_SPOT, side.position)

    enum class Side(val position: String) { LEFT("left"), RIGHT("right") }

    companion object {
        private const val SETTINGS = "camera.settings"
        private const val FISHEYE = "camera.show-fisheye"
        private const val BLIND_SPOT = "camera.show-blind-spot"

        fun decode(action: String?, argument: String? = null): CameraCommand? = when (action) {
            ToggleRecording.action -> ToggleRecording
            HideFisheye.action -> HideFisheye
            HideBlindSpot.action -> HideBlindSpot
            SETTINGS -> SettingsCategory.entries.firstOrNull { it.name == argument }?.let(::SettingsChanged)
            FISHEYE -> argument?.toIntOrNull()?.takeIf { it in 0 until CAMERA_SLOT_COUNT }?.let(::ShowFisheye)
            BLIND_SPOT -> Side.entries.firstOrNull { it.position == argument }?.let(::ShowBlindSpot)
            else -> null
        }
    }
}
