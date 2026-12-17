package io.github.hyird.evcam.service.recording

import android.content.Context
import io.github.hyird.evcam.platform.settings.SettingsStore
import io.github.hyird.evcam.service.keepalive.ManualExit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Reconnecting a sticky service is not a new trip. Never carry an override across a reboot. */
internal class RecordingTrip(
    private val context: Context,
    private val scope: CoroutineScope,
    private val showToast: (String) -> Unit,
) {
    private var lastRequest = 0L
    private val boot = ManualExit.bootCount(context)

    fun restore(): Boolean? {
        val runtime = SettingsStore.current(context).runtime
        return if (boot >= 0 && runtime.tripBoot == boot) runtime.tripRecordingWanted else null
    }

    fun save(requested: Boolean) {
        if (boot < 0) {
            showToast("无法读取开机次数，手动录制选择仅在本次服务中有效")
            return
        }
        val commit = SettingsStore.commit(context) { current ->
            current.copy(
                runtime = current.runtime.copy(
                    tripBoot = boot,
                    tripRecordingWanted = requested,
                ),
            )
        }
        lastRequest = commit.revision
        scope.launch {
            if (commit.await().isFailure && lastRequest == commit.revision) {
                showToast("本次行程录制选择保存失败，后台恢复已停用")
            }
        }
    }
}
