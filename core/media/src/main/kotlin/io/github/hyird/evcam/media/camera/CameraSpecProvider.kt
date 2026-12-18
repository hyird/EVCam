package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.domain.camera.CameraSpec
import io.github.hyird.evcam.domain.settings.SettingsSnapshot

internal val cameraPositions = listOf("front", "back", "left", "right")

internal fun cameraSpecs(mapping: SettingsSnapshot.CameraMapping) = listOf(
    CameraSpec(cameraPositions[0], "前", mapping.front),
    CameraSpec(cameraPositions[1], "后", mapping.back),
    CameraSpec(cameraPositions[2], "左", mapping.left),
    CameraSpec(cameraPositions[3], "右", mapping.right),
)
