package io.github.hyird.evcam.service

import io.github.hyird.evcam.platform.log.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** 由相机服务的主线程管理。权限和 ADB 身份独立计时，熄屏时一起取消。 */
internal class PermissionPatrol(
    private val scope: CoroutineScope,
    private val checkRoot: suspend () -> Boolean,
    private val inspect: suspend () -> Boolean,
) {
    private var job: Job? = null

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            var inspection: Job? = null
            launch {
                var interval = ROOT_INTERVAL_MS
                while (isActive) {
                    val ok = runCheck("ADB Root", checkRoot)
                    interval = if (ok) ROOT_INTERVAL_MS else (interval * 2).coerceAtMost(MAX_ROOT_INTERVAL_MS)
                    delay(interval)
                }
            }
            while (isActive) {
                // 固定分钟节拍，慢轮次跨过下一次触发时不积压任务。
                if (inspection?.isActive != true) {
                    inspection = launch { runCheck("应用权限", inspect) }
                }
                delay(60_000L)
            }
        }
    }

    private suspend fun runCheck(label: String, action: suspend () -> Boolean): Boolean =
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLog.w("PermissionPatrol", "$label 巡检失败，稍后重试", error)
            false
        }

    fun stop() {
        job?.cancel()
        job = null
    }

    private companion object {
        const val ROOT_INTERVAL_MS = 5 * 60_000L
        const val MAX_ROOT_INTERVAL_MS = 30 * 60_000L
    }
}
