package io.github.hyird.evcam.service.avoidance

import android.app.ActivityManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.SystemClock
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.service.keepalive.KeepAliveAccessibilityService

/** Worker-confined. A car may grant any subset of accessibility, top task and usage access. */
class ForegroundAppMonitor(private val context: Context) {
    private val tasks by lazy(LazyThreadSafetyMode.NONE) { context.getSystemService(ActivityManager::class.java) }
    private val usage by lazy(LazyThreadSafetyMode.NONE) { context.getSystemService(UsageStatsManager::class.java) }
    private var lastMatcher: ForegroundTargets? = null
    private var nextErrorLogMs = 0L

    fun findForegroundTarget(targets: List<String>): String? {
        if (targets.isEmpty()) return null
        val matcher = lastMatcher?.takeIf { it.targets == targets } ?: ForegroundTargets(targets).also { lastMatcher = it }
        val window = KeepAliveAccessibilityService.currentWindow()
        if (window != null) matcher.match(window.packageName, window.className)?.let { return it }
        return findByRunningTasks(matcher) ?: findByUsageEvents(matcher, System.currentTimeMillis())
    }

    private fun findByRunningTasks(matcher: ForegroundTargets): String? {
        try {
            // A parking activity can remain on top of a background task long after the driver left it.
            @Suppress("DEPRECATION")
            val top = tasks?.getRunningTasks(1)?.firstOrNull()?.topActivity ?: return null
            return matcher.match(top.packageName, top.className)
        } catch (error: RuntimeException) {
            logFailure("running task", error)
            return null
        }
    }

    private fun findByUsageEvents(matcher: ForegroundTargets, now: Long): String? {
        try {
            val events = usage?.queryEvents(matcher.startTime(now), now) ?: return null
            if (events.hasNextEvent()) {
                val event = UsageEvents.Event()
                while (events.getNextEvent(event)) {
                    val resumed = when (event.eventType) {
                        UsageEvents.Event.ACTIVITY_RESUMED -> true
                        UsageEvents.Event.ACTIVITY_PAUSED -> false
                        else -> continue
                    }
                    matcher.activity(event.packageName, event.className, event.timeStamp, resumed)
                }
            }
            return matcher.foregroundAt(now)
        } catch (error: RuntimeException) {
            logFailure("usage events", error)
            return null
        }
    }

    private fun logFailure(source: String, error: RuntimeException) {
        val now = SystemClock.elapsedRealtime()
        if (now < nextErrorLogMs) return
        nextErrorLogMs = now + 30_000L
        AppLog.w("ForegroundAppMonitor", "$source foreground check failed", error)
    }
}
