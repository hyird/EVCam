package io.github.hyird.evcam.media.playback

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** One remux at a time, off the index lane. A mount during a pass requires fresh root discovery. */
internal class RecoveryCoordinator(
    private val process: CoroutineScope,
    private val recoverFiles: () -> Unit,
    private val settled: () -> Unit,
    private val report: (Exception) -> Unit,
) {
    private val recording = MutableStateFlow(false)
    private var scheduled = false
    private var running = false
    private var rerun = false

    val busy: Boolean
        @Synchronized get() = scheduled || recordingActive

    var recordingActive: Boolean
        get() = recording.value
        @Synchronized set(active) {
            // A short start/stop may preempt the native pass even before we see its return.
            if (active && running) rerun = true
            recording.value = active
        }

    fun request() {
        synchronized(this) {
            if (scheduled) {
                if (running) rerun = true
                return
            }
            scheduled = true
        }
        schedulePass()
    }

    private fun schedulePass() {
        process.launch {
            // A new writer can start before the idle notification reaches the IO dispatcher.
            do {
                recording.first { !it }
            } while (!beginIfIdle())
            storageAttempt(Unit, report, recoverFiles)
        }.invokeOnCompletion { cause ->
            // Also release the reservation if cancelled before dispatch or while parked.
            val retry = synchronized(this) {
                running = false
                scheduled = rerun && process.isActive
                rerun = false
                scheduled
            }
            if (retry) schedulePass() else if (cause == null) settled()
        }
    }

    @Synchronized private fun beginIfIdle(): Boolean {
        if (recordingActive) return false
        running = true
        return true
    }
}
