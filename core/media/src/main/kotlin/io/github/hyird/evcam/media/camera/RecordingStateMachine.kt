package io.github.hyird.evcam.media.camera

import io.github.hyird.evcam.domain.camera.RecordingPhase

/** Only the mailbox transitions this machine. A detached writer is owned by RecordingLifetime. */
internal class RecordingStateMachine<S : Any> {
    private sealed interface State<out S> {
        data object Idle : State<Nothing>
        data object Preparing : State<Nothing>
        data class Waiting(val reason: RecordingNotice, val retryAt: Long?) : State<Nothing>
        data class Running<S>(val session: S) : State<S>
    }
    private var state: State<S> = State.Idle
    val session: S? get() = (state as? State.Running)?.session

    fun phase(progress: RecordingPhase?, retiring: RecordingPhase?): RecordingPhase = retiring ?: when (val s = state) {
        State.Idle -> RecordingPhase.IDLE
        State.Preparing -> RecordingPhase.PREPARING
        is State.Waiting -> if (s.retryAt == null) RecordingPhase.RECOVERING else RecordingPhase.FAILED
        is State.Running -> requireNotNull(progress)
    }

    fun notice(phase: RecordingPhase): RecordingNotice? = when (phase) {
        RecordingPhase.FAILED, RecordingPhase.RECOVERING -> (state as? State.Waiting)?.reason ?: RecordingNotice.WriteStalled
        RecordingPhase.STARTING -> RecordingNotice.WaitingForFrame
        else -> null
    }

    fun canPrepare(now: Long) = when (val s = state) {
        State.Idle -> true
        is State.Waiting -> s.retryAt == null || now >= s.retryAt
        else -> false
    }

    fun preparing() {
        check(state is State.Idle || state is State.Waiting)
        state = State.Preparing
    }

    fun started(session: S) {
        check(state == State.Preparing)
        state = State.Running(session)
    }

    fun invalidatePreparation() {
        if (state !is State.Running) state = State.Idle
    }

    fun retry(reason: RecordingNotice, retryAt: Long?) {
        check(state !is State.Running)
        state = State.Waiting(reason, retryAt)
    }

    fun detach(): S? = session.also { state = State.Idle }
}
