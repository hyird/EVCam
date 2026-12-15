package io.github.hyird.evcam.platform.log

import android.os.Looper
import android.os.MessageQueue.OnFileDescriptorEventListener.EVENT_INPUT
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One SOCK_SEQPACKET record from log_channel.h, reused only on the log IO lane. */
internal class NativeLogPacket {
    val bytes = ByteArray(2048)
    private val packet = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder())
    private val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    fun decode(size: Int, append: (String) -> Unit) {
        packet.rewind()
        val time = timestamp.format(Date(packet.long))
        val dropped = packet.int
        val level = packet.get().toInt().toChar()
        if (dropped != 0) append("$time W/EVCamMedia: native log overflow, dropped=$dropped")
        val body = String(bytes, packet.position(), size - packet.position(), Charsets.UTF_8)
        append("$time $level/EVCamMedia: $body")
    }
}

/** Process-owned reader. The looper only signals readiness; decoding and storage run on logIo. */
internal class NativeLogInput(fd: Int, private val ready: () -> Unit) {
    private val reader = ParcelFileDescriptor.adoptFd(fd)
    private val packet = NativeLogPacket()
    private var closed = false

    fun listen() {
        if (closed) return
        Looper.getMainLooper().queue.addOnFileDescriptorEventListener(reader.fileDescriptor, EVENT_INPUT) { _, _ ->
            ready()
            0 // Re-arm only after the IO dispatcher has drained the socket.
        }
    }

    fun drain(append: (String) -> Unit) {
        if (closed) return
        // Bound one dispatch even under a continuous driver error storm.
        repeat(1024) {
            val size = try {
                Os.read(reader.fileDescriptor, packet.bytes, 0, packet.bytes.size)
            } catch (error: ErrnoException) {
                if (error.errno == OsConstants.EAGAIN) return
                if (error.errno == OsConstants.EINTR) return@repeat
                Log.w("AppLog", "Native log channel failed", error)
                0
            }
            if (size == 0) {
                closed = true
                Looper.getMainLooper().queue.removeOnFileDescriptorEventListener(reader.fileDescriptor)
                reader.close()
                return
            }
            packet.decode(size, append)
        }
    }
}
