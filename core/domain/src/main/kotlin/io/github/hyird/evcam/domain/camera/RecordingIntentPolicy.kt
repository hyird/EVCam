package io.github.hyird.evcam.domain.camera

import io.github.hyird.evcam.domain.settings.SettingsSnapshot

/** One trip's choice. Writer progress and camera availability never change the user's intent. */
class RecordingIntentPolicy(
    var automatic: Boolean,
    manualRequest: Boolean? = null,
) {
    var manualRequest: Boolean? = manualRequest
        private set
    private var displayOn = false
    private var avoidanceStopsRecording = false

    val wanted: Boolean get() = manualRequest ?: automatic
    val requested: Boolean get() = wanted && displayOn && !avoidanceStopsRecording

    fun setConditions(displayOn: Boolean, activeAvoidance: SettingsSnapshot.Avoidance?) {
        this.displayOn = displayOn
        avoidanceStopsRecording = activeAvoidance?.stopRecording == true
    }

    // A toggle during startup, recovery or suspension cancels the pending request.
    fun toggle() = requestManually(!wanted)

    fun requestManually(record: Boolean) {
        manualRequest = record
    }
}
