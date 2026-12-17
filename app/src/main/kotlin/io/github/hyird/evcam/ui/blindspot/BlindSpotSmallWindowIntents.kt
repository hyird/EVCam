package io.github.hyird.evcam.ui.blindspot

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent

internal object BlindSpotSmallWindowIntents {
    private const val EXTRA_WINDOW_ID = "io.github.hyird.evcam.extra.BLIND_SPOT_WINDOW_ID"
    private const val EXTRA_WINDOW_MODE = "windowMode"
    private const val START_WINDOW_MODE_KEY = "start_windowmode"
    private const val START_WINDOW_MODE_SMALL = 1
    private const val WINDOW_MODE_FLOATING = 1

    fun windowId(intent: Intent): Long = intent.getLongExtra(EXTRA_WINDOW_ID, 0L)

    fun startIntent(context: Context, windowId: Long): Intent =
        Intent(context, BlindSpotSmallWindowActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(EXTRA_WINDOW_ID, windowId)
            putExtra(EXTRA_WINDOW_MODE, WINDOW_MODE_FLOATING)
        }

    fun startOptions() = ActivityOptions.makeBasic().toBundle().apply {
        putInt(START_WINDOW_MODE_KEY, START_WINDOW_MODE_SMALL)
    }
}
