package io.github.hyird.evcam.permissions

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class AdbHandshakeTest {
    private val challenge = ByteArray(20) { it.toByte() }
    private val responses = ByteArrayOutputStream()
    private val outgoing = ByteArrayOutputStream()

    private fun connected() =
        AdbProtocol.write(responses, AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, 4096, "device::\u0000".toByteArray())

    private fun auth(data: ByteArray = challenge) =
        AdbProtocol.write(responses, AdbProtocol.A_AUTH, AdbProtocol.ADB_AUTH_TOKEN, 0, data)

    private fun negotiate(sign: (ByteArray) -> ByteArray? = { error("不应访问密钥") }) =
        AdbProtocol.handshake(ByteArrayInputStream(responses.toByteArray()), outgoing, sign)

    private fun sentAfterHello(): ByteArrayInputStream {
        val stream = ByteArrayInputStream(outgoing.toByteArray())
        assertEquals(AdbProtocol.A_CNXN, AdbProtocol.read(stream).command)
        return stream
    }

    @Test fun immediateConnectSucceedsWithNoKeyAndNoPrompt() {
        connected()
        assertEquals(AdbHandshake.DIRECT, negotiate())
        assertEquals(0, sentAfterHello().available())
    }

    @Test fun missingKeyDoesNotSendPublicKey() {
        auth()
        assertEquals(AdbHandshake.AUTH_REQUIRED, negotiate { null })
        assertEquals(0, sentAfterHello().available())
    }

    @Test fun signedConnectionRequiresConfirmationFromDevice() {
        auth()
        connected()
        val signature = byteArrayOf(1, 2, 3)
        assertEquals(AdbHandshake.AUTHENTICATED, negotiate {
            assertArrayEquals(challenge, it)
            signature
        })
        val messages = sentAfterHello()
        val response = AdbProtocol.read(messages)
        assertEquals(AdbProtocol.A_AUTH, response.command)
        assertEquals(AdbProtocol.ADB_AUTH_SIGNATURE, response.arg0)
        assertArrayEquals(signature, response.data)
        assertEquals(0, messages.available())
    }

    @Test fun rejectedKeyEndsSilentHandshakeWithoutPairing() {
        auth()
        auth()
        assertEquals(AdbHandshake.AUTH_REQUIRED, negotiate { byteArrayOf(9) })
        val messages = sentAfterHello()
        assertEquals(AdbProtocol.ADB_AUTH_SIGNATURE, AdbProtocol.read(messages).arg0)
        assertEquals(0, messages.available())
    }

    @Test fun malformedChallengeIsNotAnAuthorizationFailure() {
        auth(byteArrayOf())
        assertEquals(AdbHandshake.UNEXPECTED, negotiate())
        assertEquals(0, sentAfterHello().available())
    }
}
