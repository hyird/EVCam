package io.github.hyird.evcam.vehicle

import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.vehicle.VehicleAction.KEY
import io.github.hyird.evcam.vehicle.VehicleAction.LEFT
import io.github.hyird.evcam.vehicle.VehicleAction.OFF
import io.github.hyird.evcam.vehicle.VehicleAction.RIGHT
import io.github.hyird.evcam.vehicle.VehicleEvents.Companion.CUSTOM_KEY
import io.github.hyird.evcam.vehicle.VehicleEvents.Companion.TURN_SIGNAL
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class VhalProtoDecoderTest {
    private val geelyTurn = VehicleInputs.Turn(
        property = SettingsSnapshot.DEFAULT_TURN_SIGNAL_PROP_ID,
        left = 1,
        right = 2,
        off = 0,
    )
    private val defaultInputs = VehicleInputs(
        turn = geelyTurn,
        button = SettingsSnapshot.DEFAULT_BUTTON_PROP_ID,
    )

    @Test fun grpcEndpointConstantsMatchVhalContract() {
        assertEquals("localhost", VhalProtoDecoder.HOST)
        assertEquals(40004, VhalProtoDecoder.PORT)
        assertEquals("vhal_proto.VehicleServer/StartPropertyValuesStream", VhalProtoDecoder.STREAM_METHOD)
        assertEquals("vhal_proto.VehicleServer/SendAllPropertyValuesToStream", VhalProtoDecoder.SEND_ALL_METHOD)
        assertEquals(0x11400408, VhalProtoDecoder.AOSP_TURN_SIGNAL_PROP_ID)
    }

    @Test fun zigZagSint32DecodesZeroPositiveNegativeAndExtremesInUnpackedAndPackedForms() {
        val values = listOf(0, 1, -1, 2, -2, 4, -42, 123456, -123456, Int.MAX_VALUE, Int.MIN_VALUE)
        val propId = SettingsSnapshot.DEFAULT_TURN_SIGNAL_PROP_ID
        for (expected in values) {
            val unpacked = topLevelMessage(
                wrappedProp(
                    propValueUnpacked(prop = propId, sint32Values = listOf(expected, 999)),
                ),
            )
            assertArrayEquals(
                "unpacked $expected",
                intArrayOf(1, TURN_SIGNAL, expected, propId),
                VhalProtoDecoder.decode(unpacked, defaultInputs),
            )

            val packed = topLevelMessage(
                wrappedProp(
                    propValuePacked(prop = propId, sint32Values = listOf(expected, -777)),
                ),
            )
            assertArrayEquals(
                "packed $expected",
                intArrayOf(1, TURN_SIGNAL, expected, propId),
                VhalProtoDecoder.decode(packed, defaultInputs),
            )
        }
    }

    @Test fun missingOrEmptySint32ValuesDefaultToZero() {
        val propId = SettingsSnapshot.DEFAULT_TURN_SIGNAL_PROP_ID
        val missingValues = topLevelMessage(wrappedProp(propValueUnpacked(prop = propId, sint32Values = emptyList())))
        assertArrayEquals(
            intArrayOf(1, TURN_SIGNAL, 0, propId),
            VhalProtoDecoder.decode(missingValues, defaultInputs),
        )

        val emptyPacked = topLevelMessage(wrappedProp(propValuePacked(prop = propId, sint32Values = emptyList())))
        assertArrayEquals(
            intArrayOf(1, TURN_SIGNAL, 0, propId),
            VhalProtoDecoder.decode(emptyPacked, defaultInputs),
        )
    }

    @Test fun customTurnSignalAndCustomKeyLongPressReleasePipeline() {
        val turnProp = SettingsSnapshot.DEFAULT_TURN_SIGNAL_PROP_ID
        val btnProp = SettingsSnapshot.DEFAULT_BUTTON_PROP_ID
        val payload = topLevelMessage(
            wrappedProp(propValuePacked(prop = turnProp, areaId = 0, sint32Values = listOf(1))),
            wrappedProp(propValueUnpacked(prop = btnProp, areaId = 1, sint32Values = listOf(4))),
            wrappedProp(propValueUnpacked(prop = btnProp, areaId = 1, sint32Values = listOf(0))),
            wrappedProp(propValuePacked(prop = turnProp, areaId = 0, sint32Values = listOf(2))),
            wrappedProp(propValuePacked(prop = btnProp, areaId = 1, sint32Values = listOf(4))),
            wrappedProp(propValueUnpacked(prop = turnProp, areaId = 0, sint32Values = listOf(0))),
        )

        val batch = VhalProtoDecoder.decode(payload, defaultInputs)
        assertArrayEquals(
            intArrayOf(
                6,
                TURN_SIGNAL, 1, turnProp,
                CUSTOM_KEY, 4, btnProp,
                CUSTOM_KEY, 0, btnProp,
                TURN_SIGNAL, 2, turnProp,
                CUSTOM_KEY, 4, btnProp,
                TURN_SIGNAL, 0, turnProp,
            ),
            batch,
        )

        val events = VehicleEvents().apply { configure(defaultInputs) }
        assertEquals(listOf(LEFT, KEY, RIGHT, KEY, OFF), events.accept(batch))
    }

    @Test fun aospTurnSignalMapsDirectlyWhenConfiguredAndFallsBackWhenVendorPropConfigured() {
        val aospProp = VhalProtoDecoder.AOSP_TURN_SIGNAL_PROP_ID

        // Explicit AOSP propId with standard (left=1, right=2): AOSP 2->1 (LEFT), 1->2 (RIGHT), other->0
        val explicitStandard = VehicleInputs(
            turn = VehicleInputs.Turn(property = aospProp, left = 1, right = 2, off = 0),
            button = null,
        )
        val aospStream = topLevelMessage(
            wrappedProp(propValueUnpacked(prop = aospProp, sint32Values = listOf(2))),
            wrappedProp(propValueUnpacked(prop = aospProp, sint32Values = listOf(1))),
            wrappedProp(propValueUnpacked(prop = aospProp, sint32Values = listOf(3))),
        )
        val explicitBatch = VhalProtoDecoder.decode(aospStream, explicitStandard)
        assertArrayEquals(
            intArrayOf(
                3,
                TURN_SIGNAL, 1, aospProp,
                TURN_SIGNAL, 2, aospProp,
                TURN_SIGNAL, 0, aospProp,
            ),
            explicitBatch,
        )
        val explicitEvents = VehicleEvents().apply { configure(explicitStandard) }
        assertEquals(listOf(LEFT), explicitEvents.accept(intArrayOf(1, TURN_SIGNAL, 1, aospProp)))
        assertEquals(listOf(RIGHT), explicitEvents.accept(intArrayOf(1, TURN_SIGNAL, 2, aospProp)))
        assertEquals(listOf(OFF), explicitEvents.accept(intArrayOf(1, TURN_SIGNAL, 0, aospProp)))

        // Explicit AOSP propId with user-customized native values (left=2, right=1): keeps raw sint32
        val explicitNativeValues = VehicleInputs(
            turn = VehicleInputs.Turn(property = aospProp, left = 2, right = 1, off = 0),
            button = null,
        )
        assertArrayEquals(
            intArrayOf(
                3,
                TURN_SIGNAL, 2, aospProp,
                TURN_SIGNAL, 1, aospProp,
                TURN_SIGNAL, 3, aospProp,
            ),
            VhalProtoDecoder.decode(aospStream, explicitNativeValues),
        )

        // Fallback: user kept vendor propId (557875254) with custom left/right/off, vehicle pushes AOSP 0x11400408
        val vendorWithCustomValues = VehicleInputs(
            turn = VehicleInputs.Turn(property = 557875254, left = 10, right = 20, off = 30),
            button = null,
        )
        val fallbackBatch = VhalProtoDecoder.decode(aospStream, vendorWithCustomValues)
        assertArrayEquals(
            intArrayOf(
                3,
                TURN_SIGNAL, 10, 0,
                TURN_SIGNAL, 20, 0,
                TURN_SIGNAL, 30, 0,
            ),
            fallbackBatch,
        )
        val fallbackEvents = VehicleEvents().apply { configure(vendorWithCustomValues) }
        assertEquals(listOf(LEFT), fallbackEvents.accept(intArrayOf(1, TURN_SIGNAL, 10, 0)))
        assertEquals(listOf(RIGHT), fallbackEvents.accept(intArrayOf(1, TURN_SIGNAL, 20, 0)))
        assertEquals(listOf(OFF), fallbackEvents.accept(intArrayOf(1, TURN_SIGNAL, 30, 0)))
    }

    @Test fun skipsUnknownFixed32Fixed64StringAndNegativeVarintFieldsAcrossAllLayers() {
        val btnProp = SettingsSnapshot.DEFAULT_BUTTON_PROP_ID
        val richPropValue = protoBytes {
            writeFixed64Field(2, 0x0102030405060708L) // unknown fixed64 before prop
            writeVarintField(3, -1L) // 10-byte sign-extended negative int32/int64
            writeLengthDelimitedField(9, "vendor_debug_payload".encodeToByteArray()) // string_value before prop
            writeFixed32Field(6, 0x3F800000) // fixed32 float
            writeLengthDelimitedField(5, protoBytes { writeVarint(zigZag(4)) }) // sint32 before prop!
            writeVarintField(4, -1L) // negative area_id (10-byte varint)
            writeVarintField(1, btnProp.toLong()) // prop appears after value!
            writeLengthDelimitedField(8, byteArrayOf(1, 2, 3, 4, 5)) // bytes_value after prop
        }
        val richWrapped = protoBytes {
            writeVarintField(2, 1L) // metadata before value=1
            writeFixed32Field(3, 42)
            writeLengthDelimitedField(1, richPropValue)
            writeLengthDelimitedField(1, propValueUnpacked(prop = btnProp, sint32Values = listOf(99))) // ignored second field=1
            writeFixed64Field(4, -1L)
        }
        val topLevel = protoBytes {
            writeVarintField(2, 100L)
            writeFixed32Field(3, 0xCAFEBABE.toInt())
            writeFixed64Field(4, 0x1122334455667788L)
            writeLengthDelimitedField(5, byteArrayOf(9, 8, 7))
            writeLengthDelimitedField(1, wrappedProp(propValueUnpacked(prop = 291504647, sint32Values = listOf(80))))
            writeLengthDelimitedField(1, richWrapped)
        }

        assertArrayEquals(
            intArrayOf(1, CUSTOM_KEY, 4, btnProp),
            VhalProtoDecoder.decode(topLevel, defaultInputs),
        )

        val unrelatedOnly = topLevelMessage(
            wrappedProp(propValueUnpacked(prop = 291504647, sint32Values = listOf(0))),
        )
        assertSame(VhalProtoDecoder.NO_EVENTS, VhalProtoDecoder.decode(unrelatedOnly, defaultInputs))
    }

    @Test fun malformedTruncatedAndAdversarialPayloadsNeverThrowAndPreservePriorEvents() {
        val turnProp = SettingsSnapshot.DEFAULT_TURN_SIGNAL_PROP_ID
        val validEntry = protoBytes {
            writeLengthDelimitedField(1, wrappedProp(propValueUnpacked(prop = turnProp, sint32Values = listOf(1))))
        }

        // Empty input
        assertSame(VhalProtoDecoder.NO_EVENTS, VhalProtoDecoder.decode(ByteArray(0), defaultInputs))

        // Truncated varint tag
        assertSame(VhalProtoDecoder.NO_EVENTS, VhalProtoDecoder.decode(byteArrayOf(0x80.toByte()), defaultInputs))

        // 11-byte overlong varint (must terminate within 10 bytes, no infinite loop)
        val elevenByteVarint = ByteArray(11) { if (it < 10) 0x81.toByte() else 0x01 }
        assertSame(VhalProtoDecoder.NO_EVENTS, VhalProtoDecoder.decode(elevenByteVarint, defaultInputs))

        // Field number 0 tag (wireType=2, field=0 -> tag=0x02)
        assertSame(VhalProtoDecoder.NO_EVENTS, VhalProtoDecoder.decode(byteArrayOf(0x02, 0x00), defaultInputs))

        // Illegal wire types (3=start group, 4=end group, 6, 7)
        for (illegalWire in intArrayOf(3, 4, 6, 7)) {
            val bad = byteArrayOf(((1 shl 3) or illegalWire).toByte(), 0x00)
            assertSame(VhalProtoDecoder.NO_EVENTS, VhalProtoDecoder.decode(bad, defaultInputs))
        }

        // Overlong length-delimited field exceeding buffer
        val truncatedLen = protoBytes {
            writeVarint(((1 shl 3) or 2).toLong())
            writeVarint(500L)
            writeBytes(byteArrayOf(1, 2, 3))
        }
        assertSame(VhalProtoDecoder.NO_EVENTS, VhalProtoDecoder.decode(truncatedLen, defaultInputs))

        // Negative 64-bit length varint (-1L)
        val negativeLen = protoBytes {
            writeVarint(((1 shl 3) or 2).toLong())
            writeVarint(-1L)
        }
        assertSame(VhalProtoDecoder.NO_EVENTS, VhalProtoDecoder.decode(negativeLen, defaultInputs))

        // Truncated fixed32 and fixed64 skips
        val truncatedFixed32 = byteArrayOf(((2 shl 3) or 5).toByte(), 1, 2)
        val truncatedFixed64 = byteArrayOf(((2 shl 3) or 1).toByte(), 1, 2, 3, 4, 5)
        assertSame(VhalProtoDecoder.NO_EVENTS, VhalProtoDecoder.decode(truncatedFixed32, defaultInputs))
        assertSame(VhalProtoDecoder.NO_EVENTS, VhalProtoDecoder.decode(truncatedFixed64, defaultInputs))

        // Malformed inner WrappedVehiclePropValue does not break subsequent valid entry,
        // and trailing top-level corruption preserves already-decoded events.
        val corruptedInner = protoBytes {
            writeLengthDelimitedField(1, byteArrayOf(((1 shl 3) or 6).toByte())) // bad inner wireType 6
        }
        val mixed = validEntry + corruptedInner +
            protoBytes {
                writeLengthDelimitedField(
                    1,
                    wrappedProp(propValueUnpacked(prop = turnProp, sint32Values = listOf(2))),
                )
            } + byteArrayOf(0x0A, 0x7F) // trailing truncated entry
        val recovered = VhalProtoDecoder.decode(mixed, defaultInputs)
        assertArrayEquals(
            intArrayOf(
                2,
                TURN_SIGNAL, 1, turnProp,
                TURN_SIGNAL, 2, turnProp,
            ),
            recovered,
        )
        assertTrue(recovered.isNotEmpty())
    }

    private fun topLevelMessage(vararg wrappedValues: ByteArray): ByteArray = protoBytes {
        for (wrapped in wrappedValues) {
            writeLengthDelimitedField(1, wrapped)
        }
    }

    private fun wrappedProp(propValue: ByteArray): ByteArray = protoBytes {
        writeLengthDelimitedField(1, propValue)
    }

    private fun propValueUnpacked(prop: Int, areaId: Int = 0, sint32Values: List<Int>): ByteArray = protoBytes {
        writeVarintField(1, prop.toLong() and 0xFFFF_FFFFL)
        if (areaId != 0) writeVarintField(4, areaId.toLong())
        for (v in sint32Values) {
            writeVarintField(5, zigZag(v))
        }
    }

    private fun propValuePacked(prop: Int, areaId: Int = 0, sint32Values: List<Int>): ByteArray = protoBytes {
        writeVarintField(1, prop.toLong() and 0xFFFF_FFFFL)
        if (areaId != 0) writeVarintField(4, areaId.toLong())
        writeLengthDelimitedField(
            5,
            protoBytes {
                for (v in sint32Values) {
                    writeVarint(zigZag(v))
                }
            },
        )
    }

    private fun zigZag(value: Int): Long = (((value shl 1) xor (value shr 31)).toLong()) and 0xFFFF_FFFFL

    private class ProtoWriter {
        private val out = ByteArrayOutputStream()

        fun writeVarint(value: Long) {
            var v = value
            while (v and 0x7FL.inv() != 0L) {
                out.write(((v.toInt() and 0x7F) or 0x80))
                v = v ushr 7
            }
            out.write(v.toInt())
        }

        fun writeVarintField(field: Int, value: Long) {
            writeVarint(((field shl 3) or 0).toLong())
            writeVarint(value)
        }

        fun writeFixed64Field(field: Int, value: Long) {
            writeVarint(((field shl 3) or 1).toLong())
            for (i in 0 until 8) {
                out.write(((value ushr (i * 8)) and 0xFF).toInt())
            }
        }

        fun writeLengthDelimitedField(field: Int, bytes: ByteArray) {
            writeVarint(((field shl 3) or 2).toLong())
            writeVarint(bytes.size.toLong())
            out.write(bytes)
        }

        fun writeFixed32Field(field: Int, value: Int) {
            writeVarint(((field shl 3) or 5).toLong())
            for (i in 0 until 4) {
                out.write((value ushr (i * 8)) and 0xFF)
            }
        }

        fun writeBytes(bytes: ByteArray) {
            out.write(bytes)
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }

    private fun protoBytes(block: ProtoWriter.() -> Unit): ByteArray = ProtoWriter().apply(block).toByteArray()
}
