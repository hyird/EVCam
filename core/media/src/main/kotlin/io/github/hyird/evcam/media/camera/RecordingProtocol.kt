package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.domain.settings.RecordingCodec
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.media.recording.EncodingProfile
import io.github.hyird.evcam.media.recording.RecordingMetrics
import io.github.hyird.evcam.media.recording.RecordingStage
import io.github.hyird.evcam.platform.storage.StoragePathHelper.RecordingTarget
import io.github.hyird.evcam.platform.storage.StoragePathHelper.StorageLocation
import java.io.File

/** Only a live request is polled. Losing a camera does not cancel the user's request. */
internal sealed interface RecordingEvent {
    class Request(
        val width: Int, val height: Int, val codec: RecordingCodec, val fps: Int,
        val durationMs: Long, val available: Boolean,
    ) : RecordingEvent
    data object NoCamera : RecordingEvent
    data object Stop : RecordingEvent
    data object SettingsChanged : RecordingEvent
    class Storage(val settings: SettingsSnapshot.Storage) : RecordingEvent
    data object Mounted : RecordingEvent
    class Ejected(val root: String, val observed: Destinations? = null) : RecordingEvent

    class Destinations(val sessionId: Long, val writtenId: Long, val attemptId: Long)
    class Sample(
        val observed: Destinations, val active: Boolean, val fault: RecordingStage,
        val stats: RecordingMetrics, val durationMs: Long,
    ) : RecordingEvent

    // The discovery queue transfers ownership to the selector only if this result is accepted.
    class Discovered(val work: RecordingOperation.Discover, val profiles: ArrayDeque<EncodingProfile>) : RecordingEvent
    class Prepared(val work: RecordingOperation.Probe, val result: StoragePreparation?) : RecordingEvent
    class StartBlocked(val start: RecordingOperation.Start) : RecordingEvent
    class Started(val start: RecordingOperation.Start, val sessionId: Long, val fault: RecordingStage) : RecordingEvent
    class Finished(
        val sessionId: Long, val fault: RecordingStage, val failedDestinations: List<Long>, val latest: File?,
    ) : RecordingEvent
}

/** Work and Start instances are single-use request tokens, even for identical input snapshots. */
internal sealed interface RecordingOperation {
    sealed interface Work : RecordingOperation
    class Discover(val request: RecordingEvent.Request) : Work
    class Probe(
        val sessionId: Long?, val profile: EncodingProfile, val durationMs: Long,
        val storage: SettingsSnapshot.Storage, val reserve: Long, val location: StorageLocation,
        val excludedUsb: Set<File>, val current: RecordingTarget?, val queued: RecordingTarget?,
        val stats: RecordingMetrics?, val currentId: Long?, val refreshUsb: Boolean,
    ) : Work
    class Cancel(val work: Work) : RecordingOperation
    class Start(val probe: Probe, val target: RecordingTarget) : RecordingOperation
    class ConfigureNext(
        val sessionId: Long, val destinationId: Long, val target: RecordingTarget,
        val durationMs: Long, val reserve: Long,
    ) : RecordingOperation
    class Bitrate(val sessionId: Long, val value: Int) : RecordingOperation
    class Retire(val sessionId: Long, val fault: RecordingStage, val overloaded: Boolean) : RecordingOperation
    data object ClearStorageCache : RecordingOperation
    data object RecoverPublications : RecordingOperation
}
