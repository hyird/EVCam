package io.github.hyird.evcam.update

import android.content.ActivityNotFoundException
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import org.json.JSONException
import java.io.File
import java.io.IOException

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    class Available internal constructor(val release: AppRelease) : UpdateState
    class Downloading internal constructor(val offer: Available, val percent: Int) : UpdateState
    class Ready internal constructor(val release: AppRelease, val apk: File) : UpdateState
    data object Preparing : UpdateState
    data object ManualInstall : UpdateState
    class AdbInstall internal constructor(val log: String, val success: Boolean? = null) : UpdateState
    class Notice internal constructor(val message: String) : UpdateState
}

enum class InstallMethod { ADB, MANUAL }

/** One application can have overlapping settings activities, even while a cancelled worker unwinds. */
class UpdateCoordinator {
    // Downloads and verification can target the same APK across pages.
    internal val io = Dispatchers.IO.limitedParallelism(1)
    private val installation = Semaphore(1)

    internal inline fun tryInstall(install: () -> UpdateState): UpdateState {
        if (!installation.tryAcquire()) return UpdateState.Notice("已有更新正在安装")
        return try {
            install()
        } finally {
            installation.release()
        }
    }
}

/** Main-thread owner. Dialog actions carry the offer they were rendered from, never an arbitrary file. */
class VersionUpdateManager internal constructor(
    private val operations: UpdateOperations,
    private val coordinator: UpdateCoordinator,
    private val scope: CoroutineScope,
    private val acquireRecording: suspend () -> AutoCloseable?,
    private val installByAdb: suspend (File, AppRelease, (String) -> Unit) -> Boolean,
    private val installManually: suspend (File) -> Unit,
) {
    /** installManually must suspend until the installer returns, not just until launch. */
    constructor(
        context: Context,
        coordinator: UpdateCoordinator,
        scope: CoroutineScope,
        acquireRecording: suspend () -> AutoCloseable?,
        installByAdb: suspend (File, AppRelease, (String) -> Unit) -> Boolean,
        installManually: suspend (File) -> Unit,
    ) : this(AndroidUpdateOperations(context, coordinator.io), coordinator, scope, acquireRecording, installByAdb, installManually)

    val versionName: String get() = operations.versionName
    private val current = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state = current.asStateFlow()
    private var active: Job? = null

    fun checkUpdate() {
        if (current.value !== UpdateState.Idle) return
        submit(UpdateState.Checking) {
            val release = operations.check()
            if (release == null) UpdateState.Notice("已是最新版本：v$versionName") else UpdateState.Available(release)
        }
    }

    fun download(offer: UpdateState.Available) {
        if (current.value !== offer) return
        submit(UpdateState.Downloading(offer, 0)) {
            val apk = operations.download(offer.release) { percent ->
                if (isActive && (current.value as? UpdateState.Downloading)?.offer === offer) {
                    current.value = UpdateState.Downloading(offer, percent)
                }
            }
            UpdateState.Ready(offer.release, apk)
        }
    }

    fun cancelDownload(offer: UpdateState.Available) {
        if ((current.value as? UpdateState.Downloading)?.offer !== offer) return
        val cancelled = active
        active = null
        current.value = UpdateState.Idle
        cancelled?.cancel()
    }

    fun dismiss(displayed: UpdateState) {
        if (current.value !== displayed) return
        if (displayed is UpdateState.Available || displayed is UpdateState.Ready || displayed is UpdateState.Notice ||
            displayed is UpdateState.AdbInstall && displayed.success != null
        ) current.value = UpdateState.Idle
    }

    fun install(ready: UpdateState.Ready, method: InstallMethod) {
        if (current.value !== ready) return
        submit(UpdateState.Preparing) {
            coordinator.tryInstall {
                operations.verify(ready.apk, ready.release)
                ensureActive()
                val lease = acquireRecording() ?: return@tryInstall UpdateState.Notice("录像收尾失败，已中止安装")
                lease.use {
                    ensureActive()
                    when (method) {
                        InstallMethod.ADB -> runAdb(ready)
                        InstallMethod.MANUAL -> {
                            current.value = UpdateState.ManualInstall
                            installManually(ready.apk)
                            UpdateState.Idle
                        }
                    }
                }
            }
        }
    }

    private suspend fun CoroutineScope.runAdb(ready: UpdateState.Ready): UpdateState {
        var output = ""
        current.value = UpdateState.AdbInstall(output)
        val success = installByAdb(ready.apk, ready.release) { message ->
            if (isActive && current.value is UpdateState.AdbInstall) {
                output += "$message\n"
                current.value = UpdateState.AdbInstall(output)
            }
        }
        return UpdateState.AdbInstall(output, success)
    }

    private fun submit(initial: UpdateState, work: suspend CoroutineScope.() -> UpdateState) {
        if (!scope.isActive) return
        // Claim the operation before publishing a state that may synchronously trigger cancellation.
        val task = scope.launch(start = CoroutineStart.LAZY) {
            var result: UpdateState = UpdateState.Idle
            try {
                result = try {
                    work()
                } catch (_: UpdateClient.InvalidDigest) {
                    UpdateState.Notice("安装包校验失败，请重新下载")
                } catch (_: InvalidApk) {
                    UpdateState.Notice("安装包无效，或包名、版本、签名不匹配")
                } catch (_: JSONException) {
                    UpdateState.Notice("无法解析更新信息")
                } catch (_: IOException) {
                    UpdateState.Notice("更新失败，请检查网络和存储空间")
                } catch (_: ActivityNotFoundException) {
                    UpdateState.Notice("未找到安装器")
                } catch (_: SecurityException) {
                    UpdateState.Notice(if (current.value === UpdateState.ManualInstall) "请允许 EVCam 安装应用" else "无法访问更新文件")
                }
            } finally {
                if (active === coroutineContext.job) {
                    active = null
                    current.value = if (isActive) result else UpdateState.Idle
                }
            }
        }
        active = task
        current.value = initial
        task.start()
    }
}
