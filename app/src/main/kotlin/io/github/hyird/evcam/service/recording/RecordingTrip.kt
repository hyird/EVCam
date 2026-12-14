package io.github.hyird.evcam.service.recording

import android.content.Context
import io.github.hyird.evcam.service.keepalive.ManualExit

/** Reconnecting a sticky service is not a new trip. Never carry an override across a reboot. */
internal class RecordingTrip(context: Context) {
    private val prefs = context.getSharedPreferences("recording_trip", Context.MODE_PRIVATE)
    private val boot = ManualExit.bootCount(context)

    fun restore(): Boolean? = if (boot >= 0 && prefs.getInt("boot", -1) == boot) {
        prefs.getBoolean("requested", false)
    } else null

    fun save(requested: Boolean) {
        if (boot >= 0) prefs.edit().putInt("boot", boot).putBoolean("requested", requested).apply()
    }
}
