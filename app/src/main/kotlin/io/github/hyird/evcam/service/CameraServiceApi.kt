package io.github.hyird.evcam.service

import android.util.Size
import android.view.Surface
import io.github.hyird.evcam.service.status.RecordingUiState

interface RecordingControlApi {
    fun toggleRecording()
    fun lockRecording()
}

interface UiVisibilityControlApi {
    fun setUiVisibility(visible: Boolean, hideListener: (() -> Unit)?)
}

interface MainPreviewServiceApi {
    fun isPreviewPausedByAvoidance(): Boolean
    fun compositePreviewSizeLabel(): String
    fun compositePreviewRenderedFrames(): Long
    fun compositePreviewFpsMilli(): Long
    fun attachCompositePreviewSurface(surface: Surface)
    fun detachCompositePreviewSurface(surface: Surface)
}

interface CameraServiceUiApi : RecordingControlApi, UiVisibilityControlApi, MainPreviewServiceApi {
    fun ensureReadyAfterPermissions()
    fun setUiStatusListener(listener: ((RecordingUiState) -> Unit)?)
    fun shutdownFromUi()
}

interface BlindSpotPreviewServiceApi {
    fun attachBlindSpotPreviewSurface(index: Int, surface: Surface)
    fun detachBlindSpotPreviewSurface(index: Int, surface: Surface)
    fun previewInputSize(index: Int): Size?
    fun previewIndexForPosition(position: String): Int?
    fun previewRenderedFrames(index: Int): Long
}
