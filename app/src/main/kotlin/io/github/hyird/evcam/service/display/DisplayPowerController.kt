package io.github.hyird.evcam.service.display

import io.github.hyird.evcam.service.CameraForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The main looper alone delivers edges and applies service policy synchronously. */
class DisplayPowerController(
    private val service: CameraForegroundService,
    private val scope: CoroutineScope,
    systemInteractive: Boolean,
    private val onDisplayOff: (String?) -> Unit,
    private val onDisplayOn: (String?) -> Unit,
) {
    @Volatile private var displayPowerOn = DisplayPowerState.initialValue(systemInteractive)
    private val queries = Dispatchers.IO.limitedParallelism(1)
    private var session: Job? = null

    fun isOn(): Boolean = displayPowerOn

    fun register() {
        if (session != null) return
        session = scope.launch {
            val client = EcarxDisplayPowerClient(service, this, queries, displayPowerOn, ::deliver)
            val screens = DisplayPowerCoordinator(service) { on, action ->
                if (isActive) {
                    client.broadcast(on)
                    deliver(on, action)
                }
            }
            withContext(queries) {
                screens.register()
                try {
                    client.listen()
                    // A vendor service can reject binding. Android screen events still apply.
                    awaitCancellation()
                } finally {
                    // Synchronous cleanup on this same IO lane, including during scope cancellation.
                    client.close()
                    screens.unregister()
                }
            }
        }
    }

    fun unregister() {
        session?.cancel()
        session = null
    }

    private fun deliver(on: Boolean, action: String) {
        if (on == displayPowerOn) return
        displayPowerOn = on
        if (on) onDisplayOn(action) else onDisplayOff(action)
    }
}
