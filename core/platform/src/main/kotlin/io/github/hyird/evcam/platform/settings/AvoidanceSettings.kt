package io.github.hyird.evcam.platform.settings

import android.content.Context
import android.content.SharedPreferences
import io.github.hyird.evcam.domain.settings.AvoidanceBehaviors
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.platform.settings.Preferences.Avoidance

object AvoidanceSettings {
    private val behaviors = intArrayOf(
        AvoidanceBehaviors.EXIT_FOREGROUND,
        AvoidanceBehaviors.STOP_RECORDING,
        AvoidanceBehaviors.HIDE_BLIND_SPOT,
    )

    val defaultTargets = listOf(
        AvoidanceTarget("com.geely.avm_app.MainActivity", "全景全屏"),
        AvoidanceTarget("com.geely.avm_app.AvmWindowActivity", "全景小窗"),
        AvoidanceTarget("com.geely.parking.parking.ParkingActivity", "泊车窗口"),
        AvoidanceTarget("com.geely.parking.BlankHpaActivity", "记忆泊车")
    )

    data class AvoidanceTarget(val value: String, val label: String) {
        internal val key = Avoidance.target(value)
    }

    private fun behaviorKey(behavior: Int): String = when (behavior) {
        AvoidanceBehaviors.EXIT_FOREGROUND -> Avoidance.EXIT_FOREGROUND
        AvoidanceBehaviors.STOP_RECORDING -> Avoidance.STOP_RECORDING
        AvoidanceBehaviors.HIDE_BLIND_SPOT -> Avoidance.HIDE_BLIND_SPOT
        else -> error("Unknown avoidance behavior: $behavior")
    }

    private fun behaviorMask(prefs: SharedPreferences): Int {
        var mask = 0
        for (behavior in behaviors) {
            if (prefs.getBoolean(behaviorKey(behavior), false)) mask = mask or behavior
        }
        return mask
    }

    fun behaviorMask(context: Context): Int = behaviorMask(Preferences.open(context))

    fun setBehaviorEnabled(context: Context, behavior: Int, enabled: Boolean) {
        Preferences.open(context).edit().putBoolean(behaviorKey(behavior), enabled).apply()
        AppLog.i("AvoidanceSettings", "behavior=${AvoidanceBehaviors.labels(behavior)} enabled=$enabled")
    }

    fun isBehaviorEnabled(context: Context, behavior: Int): Boolean =
        Preferences.open(context).getBoolean(behaviorKey(behavior), false)

    fun isTargetEnabled(context: Context, target: AvoidanceTarget): Boolean =
        Preferences.open(context).getBoolean(target.key, true)

    fun setTargetEnabled(context: Context, target: AvoidanceTarget, enabled: Boolean) {
        Preferences.open(context).edit().putBoolean(target.key, enabled).apply()
        AppLog.i("AvoidanceSettings", "target ${target.label} enabled=$enabled value=${target.value}")
    }

    internal fun config(context: Context): SettingsSnapshot.Avoidance {
        val prefs = Preferences.open(context)
        return SettingsSnapshot.Avoidance(
            behaviorMask = behaviorMask(prefs),
            targets = defaultTargets.mapNotNull { if (prefs.getBoolean(it.key, true)) it.value else null },
        )
    }
}
