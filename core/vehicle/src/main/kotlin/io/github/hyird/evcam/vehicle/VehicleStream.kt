package io.github.hyird.evcam.vehicle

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
    fun start()
    suspend fun next(): IntArray?
    suspend fun snapshot(): Status
}

internal class GrpcVehicleStream(
    private val inputs: VehicleInputs,
    private val current: () -> Boolean,
) : VehicleStream {
    private var channel: ManagedChannel? = null
    private lateinit var stream: ClientCall<ByteArray, ByteArray>
    private val responses = Channel<ByteArray>(1)
    @Volatile override var status: Status? = null
        private set

    override fun start() {
        if (!current()) return
        val headers = Metadata().apply {
            put(SESSION, UUID.randomUUID().toString())
            put(CLIENT, CLIENT_ID)
        }
        val transport = OkHttpChannelBuilder.forAddress(VhalProtoDecoder.HOST, VhalProtoDecoder.PORT)
            .usePlaintext()
            .intercept(MetadataUtils.newAttachHeadersInterceptor(headers))
            .build()
        channel = transport
        if (!current()) return
        stream = transport.newCall(STREAM_DESCRIPTOR, CallOptions.DEFAULT)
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
        if (!current()) return null
        return VhalProtoDecoder.decode(bytes, inputs)
    }

    override suspend fun snapshot(): Status {
        val options = CallOptions.DEFAULT.withWaitForReady().withDeadlineAfter(3, SECONDS)
        val call = checkNotNull(channel).newCall(SEND_ALL_DESCRIPTOR, options)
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
        const val CLIENT_ID = "evcam_vhal_shared_stream"
        val SESSION: Metadata.Key<String> = Metadata.Key.of("session_id", Metadata.ASCII_STRING_MARSHALLER)
        val CLIENT: Metadata.Key<String> = Metadata.Key.of("client_id", Metadata.ASCII_STRING_MARSHALLER)
        val EMPTY = ByteArray(0)
        val STREAM_DESCRIPTOR: MethodDescriptor<ByteArray, ByteArray> =
            method(VhalProtoDecoder.STREAM_METHOD, MethodDescriptor.MethodType.SERVER_STREAMING)
        val SEND_ALL_DESCRIPTOR: MethodDescriptor<ByteArray, ByteArray> =
            method(VhalProtoDecoder.SEND_ALL_METHOD, MethodDescriptor.MethodType.UNARY)

        private fun method(name: String, type: MethodDescriptor.MethodType): MethodDescriptor<ByteArray, ByteArray> =
            MethodDescriptor.newBuilder<ByteArray, ByteArray>()
                .setType(type)
                .setFullMethodName(name)
                .setRequestMarshaller(Bytes)
                .setResponseMarshaller(Bytes)
                .build()
    }
}
