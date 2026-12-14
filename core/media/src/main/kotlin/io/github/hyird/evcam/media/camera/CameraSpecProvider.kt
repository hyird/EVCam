package io.github.hyird.evcam.media.camera

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraManager
import io.github.hyird.evcam.domain.camera.CameraSpec
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.SettingsRepository

internal val cameraPositions = listOf("front", "back", "left", "right")

internal fun cameraSpecs(context: Context, manager: CameraManager): List<CameraSpec> {
    val model = SettingsRepository.vehicleConfig(context)
    val mapping = if (!model.detectFourCameraLayout) model.mapping else try {
        model.mappingFor(manager.cameraIdList)
    } catch (error: CameraAccessException) {
        AppLog.e("CameraEngine", "Cannot read ${model.label} camera layout", error)
        model.mapping
    }
    return listOf(
        CameraSpec(cameraPositions[0], "前", mapping.front),
        CameraSpec(cameraPositions[1], "后", mapping.back),
        CameraSpec(cameraPositions[2], "左", mapping.left),
        CameraSpec(cameraPositions[3], "右", mapping.right),
    )
}
