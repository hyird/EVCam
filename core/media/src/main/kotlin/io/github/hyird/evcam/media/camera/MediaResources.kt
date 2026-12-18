package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.media.playback.PlaybackRepository
import io.github.hyird.evcam.media.recording.EncoderHistory
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Semaphore

/** One process can own only one HAL/EGL pipeline, including during service recreation. */
class MediaResources(val playback: PlaybackRepository) {
    val recording = RecordingAccess(playback::setRecordingActive)
    internal val history = EncoderHistory()
    internal val recordingSafety = RecordingSafety()
    internal val devices = Semaphore(1)
    private val sessions = AtomicLong()
    internal fun nextSessionId(): Long = sessions.incrementAndGet()
}
