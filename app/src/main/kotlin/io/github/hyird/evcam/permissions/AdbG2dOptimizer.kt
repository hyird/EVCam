package io.github.hyird.evcam.permissions

/**
 * 运行时将底层图像转换服务临时迁入全核 CPU 组（优先 foreground，回退 top-app / 根 cpuset）。
 * 不执行 adb remount，不修改任何系统分区，车机重启后自动恢复。
 */
internal class AdbG2dOptimizer(
    private val adbClient: AdbShellConnection,
    private val connectAdb: () -> Boolean,
    private val log: (String) -> Unit,
    private val pause: (Long) -> Unit = Thread::sleep,
    private val diagnosticLog: (String) -> Unit = {},
) {
    private val identity = AdbShellIdentity(adbClient, connectAdb, log, pause)

    fun optimize(): Boolean {
        log("=== 一键优化 ===")
        return try {
            if (!connectAdb()) {
                diagnosticLog("manual optimize skipped: adb connect failed")
                return false
            }
            val uid = identity.shellUid()
            if (uid == null) {
                diagnosticLog("manual optimize skipped: shell uid unavailable")
                return false
            }
            if (uid != 0 && !switchToRoot(uid)) {
                diagnosticLog("manual optimize aborted: root unavailable (uid=$uid)")
                return false
            }
            log("[INFO] 正在应用临时优化...")
            val output = adbClient.executeShellCommand(OPTIMIZE_COMMAND)
            val result = output.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }.orEmpty()
            diagnosticLog("manual optimize result=${result.ifEmpty { "EMPTY" }}")
            when (result) {
                STATUS_OK -> {
                    log("✓ 优化已完成（重启车机后恢复默认）")
                    true
                }
                STATUS_NOT_FOUND -> {
                    log("✗ 当前设备无需此项优化，已跳过")
                    false
                }
                else -> {
                    log("✗ 优化未完成，请确认当前环境支持临时调整")
                    false
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (error: Exception) {
            diagnosticLog("manual optimize failed: ${error.javaClass.simpleName}")
            log("✗ 操作失败，请稍后重试")
            false
        } finally {
            adbClient.close()
        }
    }

    private fun switchToRoot(uid: Int): Boolean {
        log("[INFO] 正在请求所需调试权限...")
        val afterRestart = identity.reconnectAfter {
            adbClient.executeShellCommand("setprop service.adb.root 1 && setprop ctl.restart adbd")
        } ?: return false
        if (afterRestart == 0) return true

        val afterRetry = identity.reconnectAfter(adbClient::requestRoot) ?: return false
        if (afterRetry == 0) return true
        log("✗ 未获取到所需权限，已停止操作")
        return false
    }

    companion object {
        private const val SERVICE_PROCESS = "android.hardware.g2d@1.0-service"
        internal const val STATUS_OK = "OPT_OK"
        internal const val STATUS_ALREADY = "OPT_ALREADY"
        internal const val STATUS_NOT_FOUND = "OPT_NOT_FOUND"
        internal const val STATUS_FAILED = "OPT_FAILED"

        internal const val OPTIMIZE_COMMAND =
            "p=\$(pidof $SERVICE_PROCESS | awk '{print \$1}'); " +
                "if [ -z \"\$p\" ]; then echo $STATUS_NOT_FOUND; exit 1; fi; " +
                "if [ -w /dev/cpuset/foreground/cgroup.procs ]; then target=/dev/cpuset/foreground; " +
                "elif [ -w /dev/cpuset/top-app/cgroup.procs ]; then target=/dev/cpuset/top-app; " +
                "elif [ -w /dev/cpuset/cgroup.procs ]; then target=/dev/cpuset; " +
                "else echo $STATUS_FAILED; exit 1; fi; " +
                "if echo \"\$p\" > \"\$target/cgroup.procs\" 2>/dev/null; then echo $STATUS_OK; else echo $STATUS_FAILED; exit 1; fi"

        internal const val AUTO_OPTIMIZE_COMMAND =
            "p=\$(pidof $SERVICE_PROCESS | awk '{print \$1}'); " +
                "if [ -z \"\$p\" ]; then echo $STATUS_NOT_FOUND; exit 1; fi; " +
                "cur=\$(cat \"/proc/\$p/cpuset\" 2>/dev/null); " +
                "if [ -w /dev/cpuset/foreground/cgroup.procs ]; then target=/dev/cpuset/foreground; expected=/foreground; " +
                "elif [ -w /dev/cpuset/top-app/cgroup.procs ]; then target=/dev/cpuset/top-app; expected=/top-app; " +
                "elif [ -w /dev/cpuset/cgroup.procs ]; then target=/dev/cpuset; expected=/; " +
                "else echo $STATUS_FAILED; exit 1; fi; " +
                "if [ \"\$cur\" = \"\$expected\" ]; then echo $STATUS_ALREADY:\$cur; exit 0; fi; " +
                "if echo \"\$p\" > \"\$target/cgroup.procs\" 2>/dev/null; then echo $STATUS_OK:\${cur:-unknown}-\$expected; else echo $STATUS_FAILED; exit 1; fi"

        internal fun applyOnRootSession(
            client: AdbShellConnection,
            diagnosticLog: (String) -> Unit,
        ): Boolean {
            val output = client.executeShellCommand(AUTO_OPTIMIZE_COMMAND)
            val result = output.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }.orEmpty()
            return when {
                result.startsWith("$STATUS_ALREADY:") -> true
                result == STATUS_ALREADY -> true
                result.startsWith("$STATUS_OK:") -> {
                    diagnosticLog("auto optimize applied (${result.removePrefix("$STATUS_OK:")})")
                    true
                }
                result == STATUS_OK -> {
                    diagnosticLog("auto optimize applied")
                    true
                }
                result == STATUS_NOT_FOUND -> false
                else -> {
                    diagnosticLog("auto optimize failed (${result.ifEmpty { "EMPTY" }})")
                    false
                }
            }
        }
    }
}
