package io.github.hyird.evcam.platform.settings

import android.content.Context
import io.github.hyird.evcam.domain.settings.AvoidanceBehaviors
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.platform.log.AppLog

object AvoidanceSettings {
    val defaultTargets = listOf(
        AvoidanceTarget("com.geely.avm_app.MainActivity", "全景全屏"),
        AvoidanceTarget("com.geely.avm_app.AvmWindowActivity", "全景小窗"),
        AvoidanceTarget("com.geely.parking.parking.ParkingActivity", "泊车窗口"),
        AvoidanceTarget("com.geely.parking.BlankHpaActivity", "记忆泊车"),
    )

    data class AvoidanceTarget(val value: String, val label: String)

    fun behaviorMask(context: Context): Int =
        SettingsStore.current(context).avoidance.behaviorMask

    fun setBehaviorEnabled(context: Context, behavior: Int, enabled: Boolean) {
        SettingsStore.update(context) { current ->
            val oldMask = current.avoidance.behaviorMask
            val nextMask = if (enabled) oldMask or behavior else oldMask and behavior.inv()
            current.copy(avoidance = current.avoidance.copy(behaviorMask = nextMask))
        }
        AppLog.i("AvoidanceSettings", "behavior=${AvoidanceBehaviors.labels(behavior)} enabled=$enabled")
    }

    fun isBehaviorEnabled(context: Context, behavior: Int): Boolean =
        SettingsStore.current(context).avoidance.behaviorMask and behavior != 0

    fun isTargetEnabled(context: Context, target: AvoidanceTarget): Boolean =
        target.value in SettingsStore.current(context).avoidance.targets

    fun setTargetEnabled(context: Context, target: AvoidanceTarget, enabled: Boolean) {
        SettingsStore.update(context) { current ->
            val oldSet = current.avoidance.targets.toSet()
            val nextTargets = defaultTargets.mapNotNull { candidate ->
                val keep = if (candidate.value == target.value) enabled else candidate.value in oldSet
                candidate.value.takeIf { keep }
            }
            current.copy(avoidance = current.avoidance.copy(targets = nextTargets))
        }
        AppLog.i("AvoidanceSettings", "target ${target.label} enabled=$enabled value=${target.value}")
    }
}
