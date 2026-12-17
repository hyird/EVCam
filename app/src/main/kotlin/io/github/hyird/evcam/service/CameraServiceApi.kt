package io.github.hyird.evcam.service

import android.util.Size
import android.view.Surface
import io.github.hyird.evcam.service.preview.BlindSpotWindow
import io.github.hyird.evcam.service.preview.BlindSpotWindowRequest
import io.github.hyird.evcam.service.status.RecordingUiState
import kotlinx.coroutines.flow.StateFlow

interface RecordingControlApi {
    fun toggleRecording()
}

interface UiVisibilityControlApi {
    fun setUiVisibility(visible: Boolean, hideListener: (() -> Unit)?)
}

interface MainPreviewServiceApi {
    fun attachCompositePreviewSurface(surface: Surface): Long
    fun detachCompositePreviewSurface(lease: Long)
}

interface CameraServiceUiApi : RecordingControlApi, UiVisibilityControlApi, MainPreviewServiceApi {
    val uiState: StateFlow<RecordingUiState>
    fun ensureReadyAfterPermissions()
    fun shutdownFromUi()
}

interface BlindSpotPreviewServiceApi {
    fun openBlindSpotWindow(request: BlindSpotWindowRequest): BlindSpotWindow<Surface>?
    fun previewInputSize(index: Int): Size?
    fun previewRenderedFrames(index: Int): Long
}
