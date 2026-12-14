package io.github.hyird.evcam.platform.vehicle

import com.kooo.evcam.VhalNative
import io.grpc.CallOptions
import io.grpc.ClientCall
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Status
import io.grpc.okhttp.OkHttpChannelBuilder
import io.grpc.stub.ClientCalls
import io.grpc.stub.MetadataUtils
import io.grpc.stub.StreamObserver
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.coroutines.resume
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine

/** One channel per attempt. A null batch means the stream ended, not just an unrelated property. */
internal interface VehicleStream : AutoCloseable {
    val status: Status?
    fun start(button: Int?)
    suspend fun next(): IntArray?
    suspend fun snapshot(): Status
}

internal class GrpcVehicleStream(private val current: () -> Boolean) : VehicleStream {
    private var channel: ManagedChannel? = null
    private lateinit var stream: ClientCall<ByteArray, ByteArray>
    private val responses = Channel<ByteArray>(1)
    @Volatile override var status: Status? = null
        private set

    override fun start(button: Int?) {
        if (!VhalNative.isLoaded) {
            throw Status.FAILED_PRECONDITION.withDescription("Vehicle decoder unavailable").asRuntimeException()
        }
        // JNI configuration is process-wide. A previous service can still be winding down.
        synchronized(VhalNative) {
            if (!current()) return
            if (button != null) VhalNative.configureCustomKey(SPEED_PROPERTY, button, 0f)
        }
        val headers = Metadata().apply {
            put(SESSION, UUID.randomUUID().toString())
            put(CLIENT, "evcam_vhal_shared_stream")
        }
        val transport = OkHttpChannelBuilder.forAddress(VhalNative.getGrpcHost(), VhalNative.getGrpcPort())
            .usePlaintext()
            .intercept(MetadataUtils.newAttachHeadersInterceptor(headers))
            .build()
        channel = transport
        if (!current()) return
        val method = method(VhalNative.getStreamMethod(), MethodDescriptor.MethodType.SERVER_STREAMING)
        stream = transport.newCall(method, CallOptions.DEFAULT)
        stream.start(object : ClientCall.Listener<ByteArray>() {
            override fun onMessage(message: ByteArray) {
                // One outstanding request, so the slot is always available unless already cancelled.
                responses.trySend(message)
            }

            override fun onClose(status: Status, trailers: Metadata) {
                this@GrpcVehicleStream.status = status
                responses.close()
            }
        }, Metadata())
        stream.sendMessage(EMPTY)
        stream.halfClose()
    }

    override suspend fun next(): IntArray? {
        if (status != null || !current()) return null
        stream.request(1)
        val bytes = responses.receiveCatching().getOrNull() ?: return null
        return synchronized(VhalNative) {
            if (!current()) return null
            VhalNative.decode(bytes) ?: NO_EVENTS
        }
    }

    override suspend fun snapshot(): Status {
        val method = method(VhalNative.getSendAllMethod(), MethodDescriptor.MethodType.UNARY)
        val options = CallOptions.DEFAULT.withWaitForReady().withDeadlineAfter(3, SECONDS)
        val call = checkNotNull(channel).newCall(method, options)
        // The enclosing attempt always shuts down both RPCs in its worker-side finally block.
        return suspendCancellableCoroutine { continuation ->
            ClientCalls.asyncUnaryCall(call, EMPTY, object : StreamObserver<ByteArray> {
                override fun onNext(value: ByteArray) = Unit // Updates arrive on the property stream.
                override fun onCompleted() = continuation.resume(Status.OK)
                override fun onError(t: Throwable) = continuation.resume(Status.fromThrowable(t))
            })
        }
    }

    override fun close() {
        responses.cancel()
        channel?.shutdownNow()
        channel = null
    }

    private object Bytes : MethodDescriptor.Marshaller<ByteArray> {
        override fun stream(value: ByteArray): InputStream = ByteArrayInputStream(value)
        override fun parse(stream: InputStream): ByteArray = stream.readBytes()
    }

    private companion object {
        const val SPEED_PROPERTY = 291504647
        val SESSION = Metadata.Key.of("session_id", Metadata.ASCII_STRING_MARSHALLER)
        val CLIENT = Metadata.Key.of("client_id", Metadata.ASCII_STRING_MARSHALLER)
        val EMPTY = ByteArray(0)
        val NO_EVENTS = IntArray(0)
        fun method(name: String, type: MethodDescriptor.MethodType): MethodDescriptor<ByteArray, ByteArray> =
            MethodDescriptor.newBuilder<ByteArray, ByteArray>()
                .setType(type).setFullMethodName(name)
                .setRequestMarshaller(Bytes).setResponseMarshaller(Bytes).build()
    }
}
