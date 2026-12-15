package io.github.hyird.evcam.platform.log

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionLogTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun overflowIsVisibleAndShorterMessagesNeverIncludePreviousPayload() {
        val log = SessionLog(8)
        val input = NativeLogPacket()
        val wire = ByteBuffer.wrap(input.bytes).order(ByteOrder.nativeOrder())
        wire.putLong(1007).putInt(5).put('E'.code.toByte()).put("写入失败: USB".toByteArray())
        input.decode(wire.position(), log::append)
        wire.clear()
        wire.putLong(2098).putInt(0).put('I'.code.toByte()).put("OK".toByteArray())
        input.decode(wire.position(), log::append)
        val file = temp.newFile()
        log.persist(file)
        assertEquals(
            listOf(
                "007 W/EVCamMedia: native log overflow, dropped=5",
                "007 E/EVCamMedia: 写入失败: USB",
                "098 I/EVCamMedia: OK",
            ),
            file.readLines().map { it.substringAfter('.') },
        )
    }

    @Test fun rollingSessionKeepsBoundedUploadTailAndDoesNotDuplicateBatches() {
        val log = SessionLog(3)
        val file = temp.newFile()
        repeat(7) { i ->
            log.append("$i I/EVCamMedia: render")
            log.persist(file)
            log.persist(file)
        }
        val tail = (4..6).map { "$it I/EVCamMedia: render" }
        assertEquals(tail, log.snapshot())
        assertEquals(tail, file.readLines())
        log.append("E/CameraRecording: interrupted")
        log.persist(file)
        assertEquals(tail + "E/CameraRecording: interrupted", file.readLines())
    }

    @Test fun failedDiskSaveRetainsNativeAndApplicationEventsForUploadAndRetry() {
        val log = SessionLog(8)
        val events = listOf("W/EVCamMedia: slow swap", "E/CameraRecording: publish failed")
        log.append(events.first())
        assertThrows(IOException::class.java) { log.persist(temp.root) }
        log.append(events.last())
        assertEquals(events, log.snapshot())
        val file = File(temp.root, "retry.log")
        log.persist(file)
        assertEquals(events, file.readLines())
    }
}
