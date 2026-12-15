package io.github.hyird.evcam.permissions

import io.github.hyird.evcam.permissions.AdbProtocol.A_CLSE
import io.github.hyird.evcam.permissions.AdbProtocol.A_OKAY
import io.github.hyird.evcam.permissions.AdbProtocol.A_WRTE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

class AdbStreamTest {
    private val responses = ByteArrayOutputStream()
    private val replies = ByteArrayOutputStream()

    private fun incoming(command: Int, remote: Int, local: Int, data: String? = null) =
        AdbProtocol.write(responses, command, remote, local, data?.toByteArray())

    @Test fun delayedCloseOfPackageQueryDoesNotEndTheUidQuery() {
        incoming(A_OKAY, 42, 2)
        incoming(A_WRTE, 42, 2, "package:test.app uid:1110001\n")
        incoming(A_CLSE, 42, 2)
        incoming(A_CLSE, 42, 2)
        incoming(A_OKAY, 43, 3)
        incoming(A_WRTE, 43, 3, "0")
        incoming(A_CLSE, 42, 2)
        incoming(A_WRTE, 43, 3, "\n")
        incoming(A_CLSE, 43, 3)
        val input = ByteArrayInputStream(responses.toByteArray())
        fun read(id: Int) = buildString {
            AdbProtocol.readStream(input, replies, id) { append(it) }
        }
        assertEquals("package:test.app uid:1110001\n", read(2))
        assertEquals("0\n", read(3))
        val sent = ByteArrayInputStream(replies.toByteArray())
        val acks = buildList {
            while (sent.available() > 0) {
                val message = AdbProtocol.read(sent)
                add(Triple(message.command, message.arg0, message.arg1))
            }
        }
        assertEquals(listOf(Triple(A_OKAY, 2, 42), Triple(A_CLSE, 2, 42),
            Triple(A_OKAY, 3, 43), Triple(A_OKAY, 3, 43), Triple(A_CLSE, 3, 43)), acks)
    }

    @Test fun unrelatedOutputOrUnconfirmedOpenCannotSupplyAnIdentity() {
        for ((remote, local) in listOf(42 to 2, 42 to 3, 43 to 4, 43 to 3)) {
            responses.reset()
            if (remote != 43 || local != 3) incoming(A_OKAY, 43, 3)
            incoming(A_WRTE, remote, local, "0\n")
            incoming(A_CLSE, 43, 3)
            assertThrows(IOException::class.java) {
                AdbProtocol.readStream(ByteArrayInputStream(responses.toByteArray()), replies, 3) {
                    error("Unexpected shell output")
                }
            }
        }
    }
}
