package io.github.hyird.evcam.service

import android.util.Size
import android.view.Surface
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.service.status.RecordingUiState
import kotlinx.coroutines.flow.StateFlow

interface RecordingControlApi {
    fun toggleRecording()
}

interface UiVisibilityControlApi {
    fun setUiVisibility(visible: Boolean, hideListener: (() -> Unit)?)
}

interface MainPreviewServiceApi {
    fun attachCompositePreviewSurface(surface: Surface)
    fun detachCompositePreviewSurface(surface: Surface)
}

interface CameraServiceUiApi : RecordingControlApi, UiVisibilityControlApi, MainPreviewServiceApi {
    val uiState: StateFlow<RecordingUiState>
    fun ensureReadyAfterPermissions()
    fun shutdownFromUi()
}

interface BlindSpotPreviewServiceApi {
    fun attachBlindSpotPreviewSurface(index: Int, surface: Surface, correction: BlindSpotCorrection)
    fun updateBlindSpotPreviewCorrection(index: Int, correction: BlindSpotCorrection)
    fun detachBlindSpotPreviewSurface(index: Int, surface: Surface)
    fun dismissBlindSpotSession(sessionId: Long)
    fun previewInputSize(index: Int): Size?
    fun previewIndexForPosition(position: String): Int?
    fun previewRenderedFrames(index: Int): Long
}
