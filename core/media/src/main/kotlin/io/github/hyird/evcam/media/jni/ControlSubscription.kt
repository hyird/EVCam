package io.github.hyird.evcam.media.jni

import android.os.Looper
import android.os.MessageQueue.OnFileDescriptorEventListener
import android.os.MessageQueue.OnFileDescriptorEventListener.EVENT_INPUT
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.github.hyird.evcam.platform.log.AppLog
import java.io.FileDescriptor
import java.io.InterruptedIOException

/** A notification only invalidates a snapshot. Never borrow a JNI handle on the looper. */
internal class ControlSubscription private constructor(
    private val reader: ParcelFileDescriptor,
    private val wake: () -> Unit,
) : OnFileDescriptorEventListener, AutoCloseable {
    private val queue = Looper.getMainLooper().queue
    private val counter = ByteArray(Long.SIZE_BYTES)
    private var closed = false

    @Synchronized override fun onFileDescriptorEvents(fd: FileDescriptor, events: Int): Int {
        if (closed) return 0
        if (events and EVENT_INPUT == 0) return 0
        try {
            Os.read(fd, counter, 0, counter.size)
        } catch (error: ErrnoException) {
            if (error.errno == OsConstants.EAGAIN || error.errno == OsConstants.EINTR) return EVENT_INPUT
            AppLog.w(TAG, "Cannot read control events; using watchdog", error)
            return 0
        } catch (_: InterruptedIOException) {
            return EVENT_INPUT
        }
        wake()
        return EVENT_INPUT
    }

    // A callback may already have been dispatched when the control owner unsubscribes.
    @Synchronized override fun close() {
        if (closed) return
        closed = true
        queue.removeOnFileDescriptorEventListener(reader.fileDescriptor)
        reader.close()
    }

    companion object {
        private const val TAG = "ControlSubscription"

        fun open(handle: Long, wake: () -> Unit): ControlSubscription? {
            val fd = GlesNative.subscribe(handle)
            if (fd < 0) {
                AppLog.w(TAG, "Cannot subscribe to control events; using watchdog")
                return null
            }
            val reader = ParcelFileDescriptor.adoptFd(fd)
            val listener = ControlSubscription(reader, wake)
            try {
                listener.queue.addOnFileDescriptorEventListener(reader.fileDescriptor, EVENT_INPUT, listener)
            } catch (error: RuntimeException) {
                reader.close()
                throw error
            }
            return listener
        }
    }
}
