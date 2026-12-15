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

        val result = AdbG2dOptimizer(connection, { true }, logs::add, pause = {}).optimize()

        assertTrue(result)
        assertEquals(listOf("id -u", AdbG2dOptimizer.OPTIMIZE_COMMAND), connection.commands)
        assertTrue(connection.closed)
        assertTrue(logs.none { it.contains("g2d", ignoreCase = true) || it.contains("/dev/cpuset") })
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

    private class FakeConnection(
        private val uids: ArrayDeque<String>,
        private val optimizeOutput: String = "",
    ) : AdbShellConnection {
        val commands = mutableListOf<String>()
        var closed = false

        override fun executeShellCommand(command: String): String {
            commands += command
            return when (command) {
                "id -u" -> uids.removeFirst()
                AdbG2dOptimizer.OPTIMIZE_COMMAND -> optimizeOutput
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
