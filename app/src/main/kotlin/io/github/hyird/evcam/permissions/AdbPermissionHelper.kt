package io.github.hyird.evcam.permissions

import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.service.keepalive.KeepAliveAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.net.SocketTimeoutException

class AdbPermissionHelper(context: Context) {
    private class Callback(val scope: CoroutineScope, val onLog: (String) -> Unit)

    private val context = context.applicationContext
    private val packageName = context.packageName
    private val keyStore by lazy { AdbKeyStore(this.context) }
    private val adbClient by lazy { AdbTcpClient(keyStore) { cancelled } }

    private var successCount = 0
    private var failCount = 0
    @Volatile private var cancelled = false

    suspend fun grantAllPermissions(onLog: (String) -> Unit): Boolean =
        execute(onLog, ::doGrantAll)

    internal suspend fun inspectPermissions(): Boolean {
        val needed = withContext(Dispatchers.IO) { PermissionStatusChecker.missing(context) }
        if (needed.isEmpty()) return true
        return execute({}) { patrol(it).check(needed) }
    }

    internal suspend fun checkAdbRoot(): Boolean = execute({}) { patrol(it).checkRoot() }

    private fun patrol(callback: Callback) =
        AdbPermissionPatrol(
            client = adbClient,
            connect = {
                if (cancelled) throw InterruptedException()
                adbClient.connectLocalForPatrol()
            },
            packageName = packageName,
            appUid = Process.myUid(),
            sdk = Build.VERSION.SDK_INT,
            missing = { PermissionStatusChecker.missing(context) },
            grant = { command -> executePermissionCommand(command, callback) },
            special = specialGrantHandler(callback),
            log = { AppLog.i("PermissionPatrol", it) },
        )

    suspend fun installApk(apkPath: String, onLog: (String) -> Unit): Boolean =
        execute(onLog) { doInstallApk(apkPath, it) }

    suspend fun executeScriptFile(scriptPath: String, onLog: (String) -> Unit): Boolean =
        execute(onLog) { doExecuteScript(scriptPath, it) }

    suspend fun optimizeG2dAffinity(onLog: (String) -> Unit): Boolean =
        execute(onLog) { doOptimizeG2d(it) }

    private suspend fun execute(onLog: (String) -> Unit, work: (Callback) -> Boolean): Boolean = coroutineScope {
        val worker = async(adbIo) {
            resetState()
            val callback = Callback(this, onLog)
            runInterruptible { work(callback) }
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

            log(callback, "✓ ADB 连接成功")
            log(callback, "")
            for (command in AdbPermissionGrantPlan.build(packageName, Build.VERSION.SDK_INT)) {
                if (cancelled || !adbClient.isConnected) {
                    log(callback, "已取消")
                    break
                }
                executePermissionCommand(command, callback)
            }
            val specialGrantHandler = specialGrantHandler(callback)
            if (!cancelled && adbClient.isConnected) specialGrantHandler.handleAccessibilityService()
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

    private fun doInstallApk(apkPath: String, callback: Callback): Boolean {
        return try {
            AdbApkInstaller(
                adbClient = adbClient,
                connectAdb = { connectAdb(callback) },
                log = { message -> log(callback, message) },
            ).install(apkPath)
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
        val adbIo = Dispatchers.IO.limitedParallelism(1)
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
