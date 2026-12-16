package io.github.hyird.evcam.permissions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbG2dOptimizerTest {
    @Test
    fun runsDirectlyWhenAlreadyRootWithoutRemount() {
        val connection = FakeConnection(uids = ArrayDeque(listOf("0")), optimizeOutput = "${AdbG2dOptimizer.STATUS_OK}\n")
        val logs = mutableListOf<String>()
        val diagnostics = mutableListOf<String>()

        val result = AdbG2dOptimizer(
            connection,
            { true },
            logs::add,
            pause = {},
            diagnosticLog = diagnostics::add,
        ).optimize()

        assertTrue(result)
        assertEquals(listOf("id -u", AdbG2dOptimizer.OPTIMIZE_COMMAND), connection.commands)
        assertTrue(connection.closed)
        assertTrue(logs.none { it.contains("g2d", ignoreCase = true) || it.contains("/dev/cpuset") })
        assertEquals(listOf("manual optimize result=OPT_OK"), diagnostics)
    }

    @Test
    fun switchesToRootBeforeOptimizingWhenShellIsNonRoot() {
        val connection = FakeConnection(
            uids = ArrayDeque(listOf("2000", "2000", "0")),
            optimizeOutput = "${AdbG2dOptimizer.STATUS_OK}\n",
        )
        val logs = mutableListOf<String>()

        val result = AdbG2dOptimizer(connection, { true }, logs::add, pause = {}).optimize()

        assertTrue(result)
        assertEquals(
            listOf(
                "id -u",
                "setprop service.adb.root 1 && setprop ctl.restart adbd",
                "id -u",
                "root:",
                "id -u",
                AdbG2dOptimizer.OPTIMIZE_COMMAND,
            ),
            connection.commands,
        )
    }

    @Test
    fun stopsWithoutRunningOptimizeWhenRootUnavailable() {
        val connection = FakeConnection(uids = ArrayDeque(listOf("2000", "2000", "2000")))
        val logs = mutableListOf<String>()

        val result = AdbG2dOptimizer(connection, { true }, logs::add, pause = {}).optimize()

        assertFalse(result)
        assertFalse(AdbG2dOptimizer.OPTIMIZE_COMMAND in connection.commands)
        assertTrue(logs.any { it.contains("未获取到所需权限") })
    }

    @Test
    fun reportsFailureWhenG2dServiceMissing() {
        val connection = FakeConnection(
            uids = ArrayDeque(listOf("0")),
            optimizeOutput = "${AdbG2dOptimizer.STATUS_NOT_FOUND}\n",
        )
        val logs = mutableListOf<String>()

        val result = AdbG2dOptimizer(connection, { true }, logs::add, pause = {}).optimize()

        assertFalse(result)
        assertTrue(logs.any { it.contains("无需此项优化") })
    }

    @Test
    fun backgroundRootApplyLogsTransitionOnceAndStaysSilentWhenAlreadyOptimized() {
        val diagnostics = mutableListOf<String>()
        val migrated = FakeConnection(
            uids = ArrayDeque(),
            autoOptimizeOutput = "${AdbG2dOptimizer.STATUS_OK}:/system-background-/foreground\n",
        )
        assertTrue(AdbG2dOptimizer.applyOnRootSession(migrated, diagnostics::add))
        assertEquals(listOf(AdbG2dOptimizer.AUTO_OPTIMIZE_COMMAND), migrated.commands)
        assertEquals(listOf("auto optimize applied (/system-background-/foreground)"), diagnostics)

        val already = FakeConnection(
            uids = ArrayDeque(),
            autoOptimizeOutput = "${AdbG2dOptimizer.STATUS_ALREADY}:/foreground\n",
        )
        assertTrue(AdbG2dOptimizer.applyOnRootSession(already, diagnostics::add))
        // No duplicate diagnostic log spam once already in the target cpuset.
        assertEquals(1, diagnostics.size)
    }

    private class FakeConnection(
        private val uids: ArrayDeque<String>,
        private val optimizeOutput: String = "",
        private val autoOptimizeOutput: String = "",
    ) : AdbShellConnection {
        val commands = mutableListOf<String>()
        var closed = false

        override fun executeShellCommand(command: String): String {
            commands += command
            return when (command) {
                "id -u" -> uids.removeFirst()
                AdbG2dOptimizer.OPTIMIZE_COMMAND -> optimizeOutput
                AdbG2dOptimizer.AUTO_OPTIMIZE_COMMAND -> autoOptimizeOutput
                else -> ""
            }
        }

        override fun requestRoot(): String {
            commands += "root:"
            return "restarting adbd as root"
        }

        override fun close() {
            closed = true
        }
    }
}
