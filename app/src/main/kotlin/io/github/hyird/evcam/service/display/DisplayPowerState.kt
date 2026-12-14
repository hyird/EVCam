package io.github.hyird.evcam.service.display

/** Cold-start handoff only. Live state belongs to the service and cannot seed its successor. */
object DisplayPowerState {
    private var pending: Boolean? = null

    @Synchronized fun initialValue(systemInteractive: Boolean): Boolean {
        val value = pending ?: systemInteractive
        pending = null
        return value
    }

    @Synchronized fun updateFromAction(action: String?): Boolean? {
        val displayPowerOn = when {
            DisplayPowerActions.isDisplayOff(action) -> false
            DisplayPowerActions.isDisplayOn(action) -> true
            else -> return null
        }
        pending = displayPowerOn
        return displayPowerOn
    }
}
