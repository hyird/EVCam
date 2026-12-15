package io.github.hyird.evcam.service.recording

import android.content.Context
import io.github.hyird.evcam.platform.settings.SettingsStore
import io.github.hyird.evcam.service.keepalive.ManualExit

/** Reconnecting a sticky service is not a new trip. Never carry an override across a reboot. */
internal class RecordingTrip(private val context: Context) {
    private val boot = ManualExit.bootCount(context)

    fun restore(): Boolean? {
        val runtime = SettingsStore.current(context).runtime
        return if (boot >= 0 && runtime.tripBoot == boot) runtime.tripRecordingWanted else null
    }

    fun save(requested: Boolean) {
        if (boot < 0) return
        SettingsStore.update(context, immediateFlush = true) { current ->
            current.copy(
                runtime = current.runtime.copy(
                    tripBoot = boot,
                    tripRecordingWanted = requested,
                ),
            )
        }
    }
}
