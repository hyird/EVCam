package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.domain.camera.RecordingPhase
import io.github.hyird.evcam.media.playback.PlaybackCacheMaintainer
import io.github.hyird.evcam.media.recording.RecordingStage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// Never release the EGL display on a diagnostic timeout.
internal suspend fun Deferred<Unit>.awaitEncoderRelease(onSlow: () -> Unit) {
    if (withTimeoutOrNull(5_000L) { await() } == null) {
        onSlow()
        await()
    }
}

/** A package replacement and a writer (including one from a previous service) are mutually exclusive. */
object RecordingAccess {
    internal val lifetime = RecordingLifetime(PlaybackCacheMaintainer::setRecordingActive)
    val paused: StateFlow<Boolean> get() = lifetime.paused
    private val target = MutableStateFlow<RecordingDestinationState?>(null)
    val destination = target.asStateFlow()
    internal fun reportDestination(state: RecordingDestinationState?) { target.value = state }
    suspend fun acquire(): AutoCloseable? = lifetime.pauseForInstall()
}

/** The file owner outlives the EGL owner. Completion belongs here, not to a discarded Pipeline. */
internal class RecordingLifetime(private val activity: (Boolean) -> Unit) {
    private enum class Owner { FREE, WRITER, ENCODER_DRAIN, FILE_DRAIN }
    private val owner = MutableStateFlow(Owner.FREE)
    private val installing = MutableStateFlow(false)
    val paused = installing.asStateFlow()
    val available get() = owner.value == Owner.FREE && !installing.value
    val retiring: RecordingPhase? get() = when (owner.value) {
        Owner.ENCODER_DRAIN -> RecordingPhase.STOPPING
        Owner.FILE_DRAIN -> RecordingPhase.FINALIZING
        else -> null
    }
    private val completed = MutableStateFlow<RecordingCompletion?>(null)
    val completion = completed.asStateFlow()

    @Synchronized fun begin(): Boolean {
        if (!available) return false
        owner.value = Owner.WRITER
        activity(true)
        return true
    }

    @Synchronized fun end() {
        activity(false)
        owner.value = Owner.FREE
    }

    suspend fun pauseForInstall(): AutoCloseable? {
        val draining = synchronized(this) {
            if (installing.value) return null
            val busy = owner.value != Owner.FREE
            installing.value = true
            busy
        }
        var accepted = false
        try {
            owner.first { it == Owner.FREE }
            if (draining && completed.value?.failed == true) return null
            accepted = true
            return object : AutoCloseable {
                private var closed = false
                @Synchronized override fun close() {
                    if (!closed) {
                        closed = true
                        installing.value = false
                    }
                }
            }
        } finally {
            if (!accepted) installing.value = false
        }
    }

    fun retire(
        control: CoroutineScope,
        stop: suspend (released: () -> Unit) -> RecordingStage,
        completed: (RecordingStage) -> Unit,
    ): Deferred<Unit> {
        check(owner.compareAndSet(Owner.WRITER, Owner.ENCODER_DRAIN))
        val inputs = CompletableDeferred<Unit>()
        fun release() {
            owner.compareAndSet(Owner.ENCODER_DRAIN, Owner.FILE_DRAIN)
            inputs.complete(Unit)
        }
        control.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                val result = try {
                    stop(::release)
                } catch (_: Exception) {
                    RecordingStage.CODEC
                } finally {
                    release()
                }
                val last = this@RecordingLifetime.completed
                last.value = RecordingCompletion((last.value?.sequence ?: 0) + 1, result != RecordingStage.NONE)
                end()
                completed(result)
            }
        }
        return inputs
    }
}
