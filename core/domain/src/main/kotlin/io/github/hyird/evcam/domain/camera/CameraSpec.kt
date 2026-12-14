package io.github.hyird.evcam.domain.camera

const val CAMERA_SLOT_COUNT = 4

data class CameraSpec(
    val name: String,
    val label: String,
    val cameraId: String,
)
