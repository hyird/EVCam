package io.github.hyird.evcam.service.keepalive

import io.github.hyird.evcam.domain.settings.SettingsSnapshot.RuntimeFence

object LaunchRules {
    const val UNKNOWN_BOOT = -1

    // Android can deliver BOOT_COMPLETED late. A known matching boot always wins.
    fun exitApplies(exitBoot: Int, currentBoot: Int, bootCompleted: Boolean = false): Boolean =
        if (exitBoot == UNKNOWN_BOOT || currentBoot == UNKNOWN_BOOT) !bootCompleted
        else exitBoot == currentBoot

    fun sameExit(submitted: RuntimeFence, current: RuntimeFence): Boolean =
        submitted.manualExitGeneration == current.manualExitGeneration &&
            submitted.manualExitActive == current.manualExitActive

    fun accepts(
        exited: Boolean,
        currentGeneration: Long,
        requestedGeneration: Long,
        automatic: Boolean,
        restartEnabled: Boolean,
    ): Boolean = !exited && requestedGeneration == currentGeneration && (!automatic || restartEnabled)
}

/** Suppress a burst of equivalent wakeups, but not the first visible launch after a background attempt. */
class RestartGate {
    private var nextAt = 0L
    private var visibleAttempt = false

    fun admit(now: Long, visible: Boolean): Boolean {
        if (now < nextAt && (!visible || visibleAttempt)) return false
        nextAt = now + 3_000L
        visibleAttempt = visible
        return true
    }

    fun reset() {
        nextAt = 0L
        visibleAttempt = false
    }
}
