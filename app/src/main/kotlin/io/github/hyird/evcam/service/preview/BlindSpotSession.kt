package io.github.hyird.evcam.service.preview

import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class BlindSpotSession(
    val sessionId: Long,
    val side: String,
    val cameraIndex: Int,
    val correction: BlindSpotCorrection,
)

/**
 * Process-local reactive session state for the system small-window blind-spot Activity.
 * Eliminates the startActivity -> onCreate WeakReference close-loss race.
 */
internal object BlindSpotSessionStore {
    private val state = MutableStateFlow<BlindSpotSession?>(null)
    val flow: StateFlow<BlindSpotSession?> = state.asStateFlow()

    fun publish(session: BlindSpotSession?) {
        state.value = session
    }
}
