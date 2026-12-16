package io.github.hyird.evcam.permissions

import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.service.keepalive.KeepAliveAccessibilityService
import io.github.hyird.evcam.update.AppRelease
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.net.SocketTimeoutException

class AdbPermissionHelper(context: Context) {
    private class Callback(val scope: CoroutineScope, val onLog: (String) -> Unit)

    private val context = context.applicationContext
    private val packageName = context.packageName
    private val appUser = Process.myUid() / ANDROID_PER_USER_UID_RANGE
    private val keyStore by lazy { AdbKeyStore(this.context) }
    private val adbClient by lazy { AdbTcpClient(keyStore) { cancelled } }

    private var successCount = 0
    private var failCount = 0
    @Volatile private var cancelled = false

    suspend fun grantAllPermissions(onLog: (String) -> Unit): Boolean =
        execute(onLog, ::doGrantAll)

    internal suspend fun inspectPermissions(): Boolean {
        val needed = withContext(Dispatchers.IO) {
            PermissionStatusChecker.missing(context, includeUnboundAccessibility = true)
        }
        if (needed.isEmpty()) {
            lastInspectMessages = emptyList()
            return true
        }
        return execute({}) {
            val messages = ArrayList<String>(2)
            val ok = patrol(it, messages::add).check(needed)
            emitDeduplicatedPatrolLog(messages, isRootCheck = false)
            ok
        }
    }

    internal suspend fun checkAdbRoot(autoOptimizeG2d: Boolean = false): Boolean = execute({}) {
        val messages = ArrayList<String>(2)
        val ok = patrol(it, messages::add).checkRoot { client ->
            if (autoOptimizeG2d) {
                AdbG2dOptimizer.applyOnRootSession(client) { detail ->
                    AppLog.i(G2D_TAG, detail)
                }
            }
        }
        emitDeduplicatedPatrolLog(messages, isRootCheck = true)
        ok
    }

    private fun patrol(callback: Callback, logSink: (String) -> Unit) =
        AdbPermissionPatrol(
            client = adbClient,
            connect = {
                if (cancelled) throw InterruptedException()
                adbClient.connectLocalForPatrol()
            },
            packageName = packageName,
            appUid = Process.myUid(),
            sdk = Build.VERSION.SDK_INT,
            missing = { PermissionStatusChecker.missing(context, includeUnboundAccessibility = true) },
            grant = { command -> executePermissionCommand(command, callback) },
            special = specialGrantHandler(callback),
            log = logSink,
        )

    internal suspend fun installApk(apk: File, release: AppRelease, onLog: (String) -> Unit): Boolean =
        runAdb(onLog) { callback ->
            fun report(message: String) = log(callback, message)
            report("=== ADB 安装更新 ===")
            try {
                if (!runInterruptible { connectAdb(callback) }) return@runAdb false
                adbClient.setReadTimeout(AdbTcpClient.INSTALL_TIMEOUT_MS)
                AdbApkInstaller(adbClient::executeShellCommand, ::report).install(apk, release, appUser)
            } catch (error: CancellationException) {
                throw error
            } catch (error: SocketTimeoutException) {
                report("✗ ADB 超时，请检查应用版本后再重试")
                false
            } catch (error: Exception) {
                report("✗ ADB 安装失败，${error.message}")
                Log.e(TAG, "ADB install failed", error)
                false
            } finally {
                adbClient.close()
            }
        }

    suspend fun executeScriptFile(scriptPath: String, onLog: (String) -> Unit): Boolean =
        execute(onLog) { doExecuteScript(scriptPath, it) }

    suspend fun optimizeG2dAffinity(onLog: (String) -> Unit): Boolean =
        execute(onLog) { doOptimizeG2d(it) }

    private suspend fun execute(onLog: (String) -> Unit, work: (Callback) -> Boolean): Boolean =
        runAdb(onLog) { callback -> runInterruptible { work(callback) } }

    private suspend fun runAdb(onLog: (String) -> Unit, work: suspend (Callback) -> Boolean): Boolean = coroutineScope {
        val worker = async(adbIo) {
            resetState()
            val callback = Callback(this, onLog)
            work(callback)
        }
        try {
            worker.await()
        } finally {
            if (!worker.isCompleted) {
                cancelled = true
                // Close outside the serial queue to unblock any outstanding read.
                withContext(NonCancellable + Dispatchers.IO) { adbClient.close() }
            }
        }
    }

    private fun doGrantAll(callback: Callback): Boolean {
        log(callback, "=== ADB 一键获取权限 ===")
        return try {
            if (!connectAdb(callback)) return false

            log(callback, "✓ ADB 连接成功 (Android 用户 $appUser)")
            log(callback, "")
            for (command in AdbPermissionGrantPlan.build(
                packageName = packageName,
                sdk = Build.VERSION.SDK_INT,
                userId = appUser,
                includeReadLogs = true,
            )) {
                if (cancelled || !adbClient.isConnected) {
                    log(callback, "已取消")
                    break
                }
                executePermissionCommand(command, callback)
            }
            val specialGrantHandler = specialGrantHandler(callback)
            if (!cancelled && adbClient.isConnected) {
                specialGrantHandler.handleAccessibilityService(
                    userId = appUser,
                    forceRebind = !KeepAliveAccessibilityService.isConnected,
                )
            }
            if (!cancelled && adbClient.isConnected) specialGrantHandler.handleBatteryWhitelist()

            logGrantSummary(callback)
            failCount == 0
        } catch (e: SocketTimeoutException) {
            log(callback, "")
            log(callback, "✗ 连接超时")
            Log.e(TAG, "ADB timeout", e)
            false
        } catch (e: Exception) {
            log(callback, "")
            log(callback, "✗ 错误: ${e.message}")
            Log.e(TAG, "ADB grant all failed", e)
            false
        } finally {
            adbClient.close()
        }
    }

    private fun doExecuteScript(scriptPath: String, callback: Callback): Boolean {
        return AdbScriptExecutor(
            adbClient = adbClient,
            connectAdb = { connectAdb(callback) },
            log = { message -> log(callback, message) },
        ).executeWithRetry(scriptPath)
    }

    private fun doOptimizeG2d(callback: Callback): Boolean {
        return AdbG2dOptimizer(
            adbClient = adbClient,
            connectAdb = { connectAdb(callback) },
            log = { message -> log(callback, message) },
            diagnosticLog = { detail -> AppLog.i(G2D_TAG, detail) },
        ).optimize()
    }

    private fun connectAdb(callback: Callback): Boolean {
        adbClient.resetSession()
        adbClient.resetConnection { log(callback, it) }
        if (!adbClient.connectWithCandidates { log(callback, it) }) return false
        if (adbClient.performHandshake { log(callback, it) }) return true
        log(callback, "\n✗ ADB 连接握手失败")
        return false
    }

    private fun executePermissionCommand(command: AdbPermissionCommand, callback: Callback) {
        log(callback, "[${command.description}]")
        log(callback, "  $ ${command.shellCommand}")
        try {
            val result = adbClient.executeShellCommand(command.shellCommand).trim()
            when {
                result.isEmpty() -> markSuccess(callback, "  ✓ 成功")
                isErrorResult(result) -> markFailure(callback, "  ✗ $result")
                else -> markSuccess(callback, "  → $result")
            }
        } catch (e: Exception) {
            markFailure(callback, "  ✗ ${e.message}")
        }
    }

    private fun specialGrantHandler(callback: Callback): AdbSpecialPermissionGrantHandler =
        AdbSpecialPermissionGrantHandler(
            packageName = packageName,
            adbClient = adbClient,
            serviceClass = KeepAliveAccessibilityService::class.java.name,
            log = { message -> log(callback, message) },
            markSuccess = { message -> markSuccess(callback, message) },
            markFailure = { message -> markFailure(callback, message) },
            isErrorResult = ::isErrorResult,
            onAccessibilityApplied = PermissionStatusChecker::markAccessibilityRebindAttempted,
        )

    private fun resetState() {
        cancelled = false
        successCount = 0
        failCount = 0
    }

    private fun logGrantSummary(callback: Callback) {
        log(callback, "")
        log(callback, "=== 执行完成 ===")
        log(callback, "成功: $successCount  失败: $failCount")
        log(callback, if (failCount == 0) "所有权限已授予，请返回查看状态" else "部分权限授予失败，请检查上方日志")
    }

    private fun markSuccess(callback: Callback, message: String) {
        log(callback, message)
        successCount++
    }

    private fun markFailure(callback: Callback, message: String) {
        log(callback, message)
        failCount++
    }

    private fun isErrorResult(result: String): Boolean {
        val lower = result.lowercase()
        return ERROR_MARKERS.any { lower.contains(it) }
    }

    private fun log(callback: Callback, message: String) {
        callback.scope.launch(Dispatchers.Main) { callback.onLog(message) }
    }

    private companion object {
        const val TAG = "AdbPermissionHelper"
        const val PATROL_TAG = "PermissionPatrol"
        const val G2D_TAG = "G2dOptimizer"
        const val ANDROID_PER_USER_UID_RANGE = 100_000
        val adbIo = Dispatchers.IO.limitedParallelism(1)
        @Volatile var lastInspectMessages: List<String> = emptyList()
        @Volatile var lastRootMessages: List<String> = emptyList()

        fun emitDeduplicatedPatrolLog(messages: List<String>, isRootCheck: Boolean) {
            if (messages.isEmpty()) return
            val previous = if (isRootCheck) lastRootMessages else lastInspectMessages
            if (messages == previous) return
            if (isRootCheck) lastRootMessages = messages else lastInspectMessages = messages
            for (line in messages) AppLog.i(PATROL_TAG, line)
        }

        val ERROR_MARKERS = listOf(
            "exception",
            "error",
            "unknown permission",
            "not found",
            "failure",
            "security",
            "not allowed",
        )
    }
}
