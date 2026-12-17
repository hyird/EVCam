package io.github.hyird.evcam.permissions

import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import io.github.hyird.evcam.platform.log.AppLog
import io.github.hyird.evcam.service.keepalive.KeepAliveAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.GeneralSecurityException

internal class AdbPermissionHelper(context: Context) {
    private val app = context.applicationContext

    fun grantAllPermissions(session: AdbSession): Boolean = Grants(session).grantAll()

    suspend fun inspectPermissions(): Boolean {
        val needed = withContext(Dispatchers.IO) {
            PermissionStatusChecker.missing(app, includeUnboundAccessibility = true)
        }
        if (needed.isEmpty()) {
            lastInspectMessages = emptyList()
            return true
        }
        return patrol(isRootCheck = false) { check(needed) }
    }

    suspend fun checkAdbRoot(autoOptimizeG2d: Boolean = false): Boolean = patrol(isRootCheck = true) {
        checkRoot { client ->
            if (autoOptimizeG2d) {
                AdbG2dOptimizer.applyOnRootSession(client) { detail -> AppLog.i("G2dOptimizer", detail) }
            }
        }
    }

    private suspend fun patrol(isRootCheck: Boolean, runPatrol: AdbPermissionPatrol.() -> Boolean): Boolean =
        AdbSession.execute(app) {
            runInterruptible {
                val messages = ArrayList<String>(2)
                val grants = Grants(this)
                val ok = AdbPermissionPatrol(
                    client = client,
                    connect = client::connectLocalForPatrol,
                    packageName = app.packageName,
                    appUid = Process.myUid(),
                    sdk = Build.VERSION.SDK_INT,
                    missing = { PermissionStatusChecker.missing(app, includeUnboundAccessibility = true) },
                    grant = grants::execute,
                    special = grants.special,
                    log = messages::add,
                ).runPatrol()
                emitDeduplicatedPatrolLog(messages, isRootCheck)
                ok
            }
        }

    private inner class Grants(private val session: AdbSession) {
        private val client = session.client
        private val log = session.log
        private var successCount = 0
        private var failCount = 0
        val special = AdbSpecialPermissionGrantHandler(
            packageName = app.packageName,
            adbClient = client,
            serviceClass = KeepAliveAccessibilityService::class.java.name,
            log = log,
            markSuccess = ::markSuccess,
            markFailure = ::markFailure,
            isErrorResult = ::isErrorResult,
            onAccessibilityApplied = PermissionStatusChecker::markAccessibilityRebindAttempted,
        )

        fun grantAll(): Boolean {
            log("=== ADB 一键获取权限 ===")
            return try {
                if (!session.connect()) return false
                log("✓ ADB 连接成功 (Android 用户 ${session.userId})")
                log("")
                for (command in AdbPermissionGrantPlan.build(
                    packageName = app.packageName,
                    sdk = Build.VERSION.SDK_INT,
                    userId = session.userId,
                    includeReadLogs = true,
                )) {
                    if (!client.isConnected) return false
                    execute(command)
                }
                if (!client.isConnected) return false
                special.handleAccessibilityService(session.userId, forceRebind = !KeepAliveAccessibilityService.isConnected)
                if (!client.isConnected) return false
                special.handleBatteryWhitelist()
                log("")
                log("=== 执行完成 ===")
                log("成功: $successCount  失败: $failCount")
                log(if (failCount == 0) "所有权限已授予，请返回查看状态" else "部分权限授予失败，请检查上方日志")
                failCount == 0
            } catch (error: SocketTimeoutException) {
                log("✗ 连接超时")
                Log.e(TAG, "ADB timeout", error)
                false
            } catch (error: IOException) {
                log("✗ 错误: ${error.message}")
                Log.e(TAG, "ADB grant all failed", error)
                false
            } catch (error: GeneralSecurityException) {
                log("✗ ADB 认证失败")
                Log.e(TAG, "ADB authentication failed", error)
                false
            }
        }

        fun execute(command: AdbPermissionCommand) {
            log("[${command.description}]")
            log("  $ ${command.shellCommand}")
            try {
                val result = client.executeShellCommand(command.shellCommand).trim()
                when {
                    result.isEmpty() -> markSuccess("  ✓ 成功")
                    isErrorResult(result) -> markFailure("  ✗ $result")
                    else -> markSuccess("  → $result")
                }
            } catch (error: IOException) {
                markFailure("  ✗ ${error.message}")
            }
        }

        private fun markSuccess(message: String) {
            log(message)
            successCount++
        }

        private fun markFailure(message: String) {
            log(message)
            failCount++
        }

        private fun isErrorResult(result: String): Boolean {
            val lower = result.lowercase()
            return ERROR_MARKERS.any { lower.contains(it) }
        }
    }

    private companion object {
        const val TAG = "AdbPermissionHelper"
        const val PATROL_TAG = "PermissionPatrol"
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
