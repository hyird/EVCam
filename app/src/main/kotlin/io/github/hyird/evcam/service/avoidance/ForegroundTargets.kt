package io.github.hyird.evcam.service.avoidance

/** Preparse component names once. Keep a bounded activity watermark per configured target. */
internal class ForegroundTargets(val targets: List<String>) {
    private val rules = Array(targets.size) { Rule(targets[it]) }
    private var lastEnd = 0L

    fun match(packageName: String?, className: String?): String? = find(packageName, className)?.value

    private fun find(packageName: String?, className: String?): Rule? =
        rules.firstOrNull { it.matches(packageName, className) }

    fun startTime(now: Long): Long {
        if (now < lastEnd) {
            // UsageStats timestamps are wall clock, which can jump on a head unit's first GPS fix.
            lastEnd = 0L
            for (rule in rules) {
                rule.lastChange = 0L
                rule.resumed = false
            }
        }
        // Replay a short overlap for events arriving at the previous query boundary.
        return maxOf(now - HISTORY_MS, lastEnd - OVERLAP_MS, 0L)
    }

    fun activity(packageName: String?, className: String?, timestamp: Long, resumed: Boolean) {
        val rule = find(packageName, className) ?: return
        if (timestamp < rule.lastChange) return
        rule.lastChange = timestamp
        rule.resumed = resumed
    }

    fun foregroundAt(now: Long): String? {
        lastEnd = now
        return rules.firstOrNull { it.resumed && it.lastChange >= now - HISTORY_MS }?.value
    }

    private class Rule(val value: String) {
        var lastChange = 0L
        var resumed = false
        private val component = '/' in value
        private val packageName = when {
            component -> value.substringBefore('/')
            value.none(Char::isUpperCase) -> value
            else -> value.substringBeforeLast('.', "")
        }
        private val className = if (component) value.substringAfter('/').let {
            if (it.startsWith('.')) packageName + it else it
        } else null

        fun matches(pkg: String?, cls: String?): Boolean =
            value == pkg || value == cls ||
                (packageName.isNotEmpty() && packageName == pkg && (cls.isNullOrBlank() || className == cls))
    }

    private companion object {
        const val HISTORY_MS = 60_000L
        const val OVERLAP_MS = 1_000L
    }
}
