package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.media.recording.EncodingProfile

internal sealed interface RecordingState {
    sealed interface Resting : RecordingState
    data object Idle : Resting
    class Waiting(val reason: RecordingNotice, val retryAt: Long? = null) : Resting
    class Preparing(val work: RecordingOperation.Work) : RecordingState
    class Starting(val start: RecordingOperation.Start, val cancelled: Resting? = null) : RecordingState
    class Retiring(val sessionId: Long, val destinations: SegmentDestinations, val next: Resting) : RecordingState
}

/** No native handles, camera slots, jobs or listeners can escape into the decision state. */
internal data class RecordingSession(
    val id: Long,
    val profile: EncodingProfile,
    val destinations: SegmentDestinations,
    val durationMs: Long,
    val reserve: Long,
    val nextProbeAt: Long,
    val probe: RecordingOperation.Probe? = null,
    val refreshUsb: Boolean = false,
    val preparedSegment: Int = -1,
    val reserveAt: Long = Long.MAX_VALUE,
    val segment: Int = 0,
    val bitrate: Int = profile.bitrate,
    val requestedBitrate: Int = profile.bitrate,
) : RecordingState
