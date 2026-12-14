package io.github.hyird.evcam.permissions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AdbScriptExecutorTest {
    @Test fun confirmedRootSkipsBothRequestsAndHandlesEitherLineEnding() {
        val connection = TestConnection("0\r\n", "0\n")
        assertTrue(connection.execute())
        assertEquals(listOf("remount", "script"), connection.actions)
        assertFalse(connection.connected)
    }

    @Test fun restartMayDropTheConnectionBeforeReturningAResponse() {
        val connection = TestConnection("2000", "0", "0").apply {
            disconnectOnRestart = true
            unavailableAfterRestart = 1
        }
        assertTrue(connection.execute())
        assertEquals(listOf("properties", "remount", "script"), connection.actions)
        assertFalse(connection.connected)
    }

    @Test fun nonRootAfterRestartGetsOneAdbRootAttemptAndRequiresFreshUid() {
        val connection = TestConnection("2000", "2000", "0", "0")
        assertTrue(connection.execute())
        assertEquals(listOf("properties", "adb root", "remount", "script"), connection.actions)
        assertFalse(connection.connected)
    }

    @Test fun successMessagesCannotAuthorizeANonRootShell() {
        val connection = TestConnection("2000", "2000", "2000")
        assertFalse(connection.execute())
        assertEquals(listOf("properties", "adb root"), connection.actions)
        assertTrue(connection.messages.any { "[ERROR]" in it && "2000" in it })
        assertFalse(connection.connected)
    }

    @Test fun invalidUidNeverTriggersRootOrPartitionOperations() {
        for (output in listOf("", "-1", "+0", "00", "uid=0(root)", "2000\n0", "error: uid=0")) {
            val connection = TestConnection(output)
            assertFalse(connection.execute())
            assertTrue(connection.actions.isEmpty())
            assertFalse(connection.connected)
        }
    }

    @Test fun lostUidResponseAfterRestartStopsBeforeFurtherChanges() {
        val connection = TestConnection("2000")
        assertFalse(connection.execute())
        assertEquals(listOf("properties"), connection.actions)
        assertTrue(connection.messages.any { "无法读取" in it && "UID" in it })
        assertFalse(connection.connected)
    }

    @Test fun unavailableDaemonStopsWithoutReplayingTheRestart() {
        val connection = TestConnection("2000").apply { unavailableAfterRestart = 10 }
        assertFalse(connection.execute())
        assertEquals(listOf("properties"), connection.actions)
        assertTrue(connection.messages.any { "无法重新连接" in it })
        assertFalse(connection.connected)
    }

    @Test fun losingRootAfterRemountPreventsScriptExecution() {
        val connection = TestConnection("0", "2000")
        assertFalse(connection.execute())
        assertEquals(listOf("remount"), connection.actions)
        assertFalse(connection.connected)
    }

    @Test fun interruptedWaitDoesNotReconnect() {
        val connection = TestConnection("2000", "0")
        try {
            assertFalse(connection.execute { throw InterruptedException() })
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(listOf("properties"), connection.actions)
            assertFalse(connection.connected)
        } finally {
            Thread.interrupted()
        }
    }

    private class TestConnection(vararg replies: String) : AdbScriptConnection {
        private val uids = ArrayDeque(replies.toList())
        var disconnectOnRestart = false
        var unavailableAfterRestart = 0
        var connected = false
        val actions = mutableListOf<String>()
        val messages = mutableListOf<String>()

        fun execute(pause: (Long) -> Unit = {}) = AdbScriptExecutor(this, connectAdb = {
            assertFalse(connected)
            if (actions.isNotEmpty() && unavailableAfterRestart > 0) {
                unavailableAfterRestart--
                false
            } else {
                connected = true
                true
            }
        }, log = messages::add, pause = pause).executeWithRetry("test.sh")

        override fun executeShellCommand(command: String): String {
            assertTrue(connected)
            if (command == "id -u") return uids.removeFirstOrNull() ?: throw IOException("disconnected")
            assertEquals("setprop service.adb.root 1 && setprop ctl.restart adbd", command)
            actions += "properties"
            connected = false
            if (disconnectOnRestart) throw IOException("adbd restarting")
            return ""
        }

        override fun requestRoot(): String {
            assertTrue(connected)
            actions += "adb root"
            connected = false
            return "restarting adbd as root"
        }

        override fun remount(): String {
            assertTrue(connected)
            actions += "remount"
            return "OK"
        }

        override fun setReadTimeout(timeoutMs: Int) = Unit
        override fun executeShellCommandStreaming(command: String, log: (String) -> Unit): Boolean {
            assertTrue(connected)
            actions += "script"
            return true
        }

        override fun close() { connected = false }
    }
}
