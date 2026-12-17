package io.github.hyird.evcam.permissions

import android.content.Context
import io.github.hyird.evcam.platform.log.AppLog
import kotlinx.coroutines.runInterruptible

internal enum class PermissionAction {
    GRANT, OPTIMIZE, WHITELIST_SETUP, WHITELIST_RESTORE;

    suspend fun execute(context: Context, onLog: (String) -> Unit): Boolean {
        val app = context.applicationContext
        return AdbSession.execute(app, onLog) {
            // The same admission covers whitelist asset preparation and cleanup, even when
            // a replacement settings page requests another operation during cancellation.
            runInterruptible {
                when (this@PermissionAction) {
                    GRANT -> AdbPermissionHelper(app).grantAllPermissions(this)
                    OPTIMIZE -> AdbG2dOptimizer(
                        adbClient = client,
                        connectAdb = ::connect,
                        log = log,
                        diagnosticLog = { AppLog.i("G2dOptimizer", it) },
                    ).optimize()
                    WHITELIST_SETUP -> SystemWhitelistHelper(app, this).executeWhitelistSetup()
                    WHITELIST_RESTORE -> SystemWhitelistHelper(app, this).executeWhitelistRestore()
                }
            }
        }
    }
}
