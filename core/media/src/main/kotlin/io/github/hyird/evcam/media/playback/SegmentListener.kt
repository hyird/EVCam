package io.github.hyird.evcam.media.playback

import io.github.hyird.evcam.domain.storage.PlaybackIdentity
import io.github.hyird.evcam.media.camera.MediaResources
import io.github.hyird.evcam.media.recording.RecordingStage
import io.github.hyird.evcam.media.recording.SegmentPhase
import java.io.File

internal data class SegmentResult(
    val sessionId: Long,
    val segmentId: Long,
    val destinationId: Long,
    val phase: SegmentPhase,
    val fault: RecordingStage,
    val identity: PlaybackIdentity?,
)

/** A writer joins its retired track before reporting the next result, including a failed start. */
internal class SegmentListener(
    val sessionId: Long,
    private val publish: (String, ByteArray?, PlaybackIdentity?) -> Unit,
) {
    constructor(resources: MediaResources) : this(resources.nextSessionId(), resources.playback::segmentFinalized)

    private var bound = false
    @Volatile var latest: File? = null
        private set
    @Volatile var lastResult: SegmentResult? = null
        private set
    // A failure ends the writer. At most its retired and current tracks can both fail.
    private val failures = ArrayDeque<SegmentResult>(2)

    @Synchronized fun bindNativeSession(): Long {
        if (bound) return 0
        bound = true
        return sessionId
    }

    @Synchronized fun failedDestination(): Long? = failures.removeFirstOrNull()?.destinationId

    fun onNativeSegmentResult(
        session: Long, segment: Long, destination: Long, phaseCode: Int, faultCode: Int,
        path: String?, rgba: ByteArray?, identity: PlaybackIdentity?,
    ) {
        if (session != sessionId || segment <= (lastResult?.segmentId ?: -1L)) return
        val phase = SegmentPhase.fromCode(phaseCode) ?: return
        val fault = RecordingStage.fromCode(faultCode)
        val result = SegmentResult(session, segment, destination, phase, fault, identity)
        if (phase == SegmentPhase.PUBLISHED) {
            if (fault != RecordingStage.NONE || path == null) return
            latest = File(path)
            lastResult = result
            publish(path, if (identity != null) rgba else null, identity)
        } else {
            if (fault == RecordingStage.NONE) return
            if (phase == SegmentPhase.FINALIZING || phase == SegmentPhase.VALIDATING || phase == SegmentPhase.PUBLISHING) {
                synchronized(this) { failures.addLast(result) }
            }
            lastResult = result
        }
    }
}
