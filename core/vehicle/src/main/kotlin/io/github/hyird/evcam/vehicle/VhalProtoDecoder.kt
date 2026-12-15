package io.github.hyird.evcam.vehicle

import io.github.hyird.evcam.vehicle.VehicleEvents.Companion.CUSTOM_KEY
import io.github.hyird.evcam.vehicle.VehicleEvents.Companion.TURN_SIGNAL

/**
 * Stateless pure-Kotlin AOSP VehicleHalProto wire decoder replacing libvhal_decoder.so.
 *
 * Emits event batches in the compact IntArray format `[count, type, value, prop, ...]`
 * consumed by [VehicleEvents.accept], allocating nothing on frames with no matching properties.
 */
internal object VhalProtoDecoder {
    const val HOST = "localhost"
    const val PORT = 40004
    const val STREAM_METHOD = "vhal_proto.VehicleServer/StartPropertyValuesStream"
    const val SEND_ALL_METHOD = "vhal_proto.VehicleServer/SendAllPropertyValuesToStream"
    const val AOSP_TURN_SIGNAL_PROP_ID = 0x11400408

    private const val WIRE_VARINT = 0
    private const val WIRE_FIXED64 = 1
    private const val WIRE_LENGTH_DELIMITED = 2
    private const val WIRE_FIXED32 = 5

    private const val AOSP_SIGNAL_RIGHT = 1
    private const val AOSP_SIGNAL_LEFT = 2

    val NO_EVENTS = IntArray(0)

    fun decode(data: ByteArray, inputs: VehicleInputs): IntArray {
        val end = data.size
        if (end == 0) return NO_EVENTS
        var out: IntArray? = null
        var count = 0
        var pos = 0

        fun emit(type: Int, value: Int, prop: Int) {
            var buf = out
            val needed = 1 + (count + 1) * 3
            if (buf == null) {
                buf = IntArray(4)
                out = buf
            } else if (needed > buf.size) {
                buf = buf.copyOf(maxOf(buf.size * 2, needed))
                out = buf
            }
            val offset = 1 + count * 3
            buf[offset] = type
            buf[offset + 1] = value
            buf[offset + 2] = prop
            count++
            buf[0] = count
        }

        while (pos < end) {
            readVarint(data, pos, end, { return finish(out, count) }) { rawTag, afterTag ->
                if (rawTag < 8L || rawTag > 0xFFFF_FFFFL) return finish(out, count)
                val tag = rawTag.toInt()
                val field = tag ushr 3
                val wireType = tag and 7
                if (field == 1 && wireType == WIRE_LENGTH_DELIMITED) {
                    readLength(data, afterTag, end, { return finish(out, count) }) { len, wrappedStart ->
                        val wrappedEnd = wrappedStart + len
                        decodeWrappedPropValue(data, wrappedStart, wrappedEnd, inputs, ::emit)
                        pos = wrappedEnd
                    }
                } else {
                    val skipped = skipField(data, afterTag, end, wireType)
                    if (skipped < 0) return finish(out, count)
                    pos = skipped
                }
            }
        }
        return finish(out, count)
    }

    private fun finish(out: IntArray?, count: Int): IntArray {
        if (out == null || count == 0) return NO_EVENTS
        val exactSize = 1 + count * 3
        return if (out.size == exactSize) out else out.copyOf(exactSize)
    }

    private inline fun decodeWrappedPropValue(
        data: ByteArray,
        start: Int,
        end: Int,
        inputs: VehicleInputs,
        emit: (type: Int, value: Int, prop: Int) -> Unit,
    ) {
        var pos = start
        while (pos < end) {
            readVarint(data, pos, end, { return }) { rawTag, afterTag ->
                if (rawTag < 8L || rawTag > 0xFFFF_FFFFL) return
                val tag = rawTag.toInt()
                val field = tag ushr 3
                val wireType = tag and 7
                if (field == 1 && wireType == WIRE_LENGTH_DELIMITED) {
                    readLength(data, afterTag, end, { return }) { len, propStart ->
                        decodePropValue(data, propStart, propStart + len, inputs, emit)
                        return
                    }
                } else {
                    val skipped = skipField(data, afterTag, end, wireType)
                    if (skipped < 0) return
                    pos = skipped
                }
            }
        }
    }

    private inline fun decodePropValue(
        data: ByteArray,
        start: Int,
        end: Int,
        inputs: VehicleInputs,
        emit: (type: Int, value: Int, prop: Int) -> Unit,
    ) {
        var hasProp = false
        var prop = 0
        var hasIntVal = false
        var firstIntVal = 0
        var pos = start

        while (pos < end) {
            readVarint(data, pos, end, { return }) { rawTag, afterTag ->
                if (rawTag < 8L || rawTag > 0xFFFF_FFFFL) return
                val tag = rawTag.toInt()
                val field = tag ushr 3
                val wireType = tag and 7
                when {
                    field == 1 && wireType == WIRE_VARINT -> {
                        readVarint(data, afterTag, end, { return }) { rawVal, next ->
                            prop = rawVal.toInt()
                            hasProp = true
                            pos = next
                        }
                    }
                    field == 4 && wireType == WIRE_VARINT -> {
                        // areaId (int32 varint, currently unused for matching)
                        readVarint(data, afterTag, end, { return }) { _, next ->
                            pos = next
                        }
                    }
                    field == 5 && wireType == WIRE_VARINT -> {
                        readVarint(data, afterTag, end, { return }) { rawVal, next ->
                            if (!hasIntVal) {
                                firstIntVal = decodeZigZag32(rawVal.toInt())
                                hasIntVal = true
                            }
                            pos = next
                        }
                    }
                    field == 5 && wireType == WIRE_LENGTH_DELIMITED -> {
                        readLength(data, afterTag, end, { return }) { len, packedStart ->
                            val packedEnd = packedStart + len
                            var p = packedStart
                            while (p < packedEnd) {
                                readVarint(data, p, packedEnd, { return }) { rawVal, next ->
                                    if (!hasIntVal) {
                                        firstIntVal = decodeZigZag32(rawVal.toInt())
                                        hasIntVal = true
                                    }
                                    p = next
                                }
                            }
                            pos = packedEnd
                        }
                    }
                    else -> {
                        val skipped = skipField(data, afterTag, end, wireType)
                        if (skipped < 0) return
                        pos = skipped
                    }
                }
            }
        }

        if (!hasProp) return
        val intVal = if (hasIntVal) firstIntVal else 0

        val turn = inputs.turn
        if (turn != null) {
            if (prop == turn.property) {
                val mapped = if (prop == AOSP_TURN_SIGNAL_PROP_ID && turn.left == 1 && turn.right == 2) {
                    when (intVal) {
                        AOSP_SIGNAL_LEFT -> 1
                        AOSP_SIGNAL_RIGHT -> 2
                        else -> 0
                    }
                } else {
                    intVal
                }
                emit(TURN_SIGNAL, mapped, prop)
            } else if (prop == AOSP_TURN_SIGNAL_PROP_ID) {
                val mapped = when (intVal) {
                    AOSP_SIGNAL_LEFT -> turn.left
                    AOSP_SIGNAL_RIGHT -> turn.right
                    else -> turn.off
                }
                emit(TURN_SIGNAL, mapped, 0)
            }
        }

        val button = inputs.button
        if (button != null && prop == button) {
            emit(CUSTOM_KEY, intVal, prop)
        }
    }

    internal fun decodeZigZag32(raw: Int): Int = (raw ushr 1) xor -(raw and 1)

    private fun skipField(data: ByteArray, pos: Int, end: Int, wireType: Int): Int {
        when (wireType) {
            WIRE_VARINT -> readVarint(data, pos, end, { return -1 }) { _, next -> return next }
            WIRE_FIXED64 -> return if (end - pos >= 8) pos + 8 else -1
            WIRE_LENGTH_DELIMITED -> readLength(data, pos, end, { return -1 }) { len, contentStart ->
                return contentStart + len
            }
            WIRE_FIXED32 -> return if (end - pos >= 4) pos + 4 else -1
        }
        return -1
    }

    private inline fun readLength(
        data: ByteArray,
        pos: Int,
        end: Int,
        onInvalid: () -> Nothing,
        onValid: (len: Int, contentStart: Int) -> Unit,
    ) {
        readVarint(data, pos, end, onInvalid) { rawLen, contentStart ->
            if (rawLen < 0L || rawLen > (end - contentStart).toLong()) onInvalid()
            onValid(rawLen.toInt(), contentStart)
        }
    }

    private inline fun readVarint(
        data: ByteArray,
        pos: Int,
        end: Int,
        onInvalid: () -> Nothing,
        onValid: (value: Long, nextPos: Int) -> Unit,
    ) {
        var result = 0L
        var p = pos
        var shift = 0
        while (shift < 64) {
            if (p >= end) onInvalid()
            val b = data[p++].toInt()
            if (shift == 63 && b !in 0..1) onInvalid()
            result = result or ((b and 0x7F).toLong() shl shift)
            if (b >= 0) {
                onValid(result, p)
                return
            }
            shift += 7
        }
        onInvalid()
    }
}
