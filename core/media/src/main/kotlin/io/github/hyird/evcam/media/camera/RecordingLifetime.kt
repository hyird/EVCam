package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.media.recording.RecordingStage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** The file owner can outlive the EGL owner, including across service recreation. */
internal class RecordingLifetime(private val activity: (Boolean) -> Unit) {
    private val busy = AtomicBoolean()
    val available get() = !busy.get()

    fun begin(): Boolean {
        if (!busy.compareAndSet(false, true)) return false
        activity(true)
        return true
    }

    fun end() {
        activity(false)
        busy.set(false)
    }

    /** Detach before returning to the mailbox. Only the first barrier gates EGL destruction. */
    fun retire(
        control: CoroutineScope,
        stop: suspend (released: () -> Unit) -> RecordingStage,
        completed: (RecordingStage) -> Unit,
    ): Deferred<Unit> {
        val inputs = CompletableDeferred<Unit>()
        control.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                val result = try {
                    stop { inputs.complete(Unit) }
                } catch (_: Throwable) {
                    RecordingStage.CODEC
                } finally {
                    inputs.complete(Unit)
                    end()
                }
                completed(result)
            }
        }
        return inputs
    }
}
