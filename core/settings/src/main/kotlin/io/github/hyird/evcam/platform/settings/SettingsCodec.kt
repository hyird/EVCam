package io.github.hyird.evcam.platform.settings

import io.github.hyird.evcam.domain.camera.CAMERA_SLOT_COUNT
import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.domain.settings.FisheyeParams
import io.github.hyird.evcam.domain.settings.RecordingCodec
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.UTFDataFormatException
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.CheckedOutputStream

/** Deterministic binary codec for the single versioned settings snapshot. */
internal object SettingsCodec {
    private const val MAGIC = 0x45565332 // "EVS2"
    private const val VERSION = 3
    private const val MAX_TARGETS = 64

    fun encode(record: SettingsRecord, output: OutputStream) {
        val snapshot = record.snapshot
        val checksum = CRC32()
        val out = DataOutputStream(CheckedOutputStream(output, checksum))
        out.writeInt(MAGIC)
        out.writeInt(VERSION)
        out.writeLong(record.revision)

        // Startup
        out.writeBoolean(snapshot.startup.autoStartOnBoot)
        out.writeBoolean(snapshot.startup.autoStartRecording)
        out.writeBoolean(snapshot.startup.autoOptimizeG2d)

        // Vehicle
        out.writeUTF(snapshot.vehicle.modelId)
        with(snapshot.vehicle.customMapping) {
            out.writeUTF(front)
            out.writeUTF(back)
            out.writeUTF(left)
            out.writeUTF(right)
        }

        // Recording
        out.writeInt(snapshot.recording.resolutionWidth.coerceAtLeast(0))
        out.writeInt(snapshot.recording.resolutionHeight.coerceAtLeast(0))
        out.writeInt(snapshot.recording.segmentMinutes)
        out.writeUTF(snapshot.recording.codec.name)

        // Storage
        out.writeUTF(snapshot.storage.location)
        writeNullableString(out, snapshot.storage.detectedUsbPath)
        writeNullableString(out, snapshot.storage.customUsbPath)
        out.writeInt(snapshot.storage.reservedGb.coerceIn(0, SettingsSnapshot.MAX_RESERVED_SPACE_GB))

        // CustomKey
        out.writeBoolean(snapshot.customKey.enabled)
        out.writeInt(snapshot.customKey.buttonPropId)

        // Avoidance
        out.writeInt(snapshot.avoidance.behaviorMask)
        val targets = snapshot.avoidance.targets
        if (targets.size > MAX_TARGETS) throw IOException("Too many avoidance targets")
        out.writeInt(targets.size)
        targets.forEach(out::writeUTF)

        // BlindSpot
        with(snapshot.blindSpot) {
            out.writeBoolean(enabled)
            out.writeInt(turnSignalPropId)
            out.writeBoolean(correctionEnabled)
            out.writeUTF(windowMode)
            out.writeInt(leftValue)
            out.writeInt(rightValue)
            out.writeInt(offValue)
            out.writeInt(hideDelaySeconds.coerceIn(SettingsSnapshot.MIN_HIDE_DELAY_SECONDS, SettingsSnapshot.MAX_HIDE_DELAY_SECONDS))
            writeCorrection(out, leftCorrection)
            writeCorrection(out, rightCorrection)
            writeOverlay(out, leftOverlay)
            writeOverlay(out, rightOverlay)
            with(secondaryDisplay) {
                out.writeBoolean(enabled)
                out.writeInt(displayId)
                out.writeInt(rotation)
                out.writeInt(x)
                out.writeInt(y)
                out.writeInt(width)
                out.writeInt(height)
                out.writeBoolean(showBorder)
            }
        }

        // Fisheye
        with(snapshot.fisheye) {
            out.writeBoolean(enabled)
            for (i in 0 until CAMERA_SLOT_COUNT) writeFisheyeParams(out, paramsForIndex(i))
            out.writeBoolean(blindSpotEnabled)
            for (i in 0 until CAMERA_SLOT_COUNT) writeFisheyeParams(out, blindSpotParamsForIndex(i))
        }

        // RuntimeFence
        with(snapshot.runtime) {
            out.writeBoolean(manualExitActive)
            out.writeInt(manualExitBoot)
            out.writeLong(manualExitGeneration)
            out.writeInt(tripBoot)
            out.writeByte(when (tripRecordingWanted) {
                null -> -1
                false -> 0
                true -> 1
            })
        }
        out.writeInt(checksum.value.toInt())
        out.flush()
    }

    /** Only a positively absent file may start with writable defaults. */
    fun load(open: () -> InputStream?): SettingsLoad = try {
        open()?.use { SettingsLoad.Loaded(decode(it)) } ?: SettingsLoad.Missing
    } catch (error: SettingsFailure) {
        SettingsLoad.Protected(error)
    } catch (error: EOFException) {
        SettingsLoad.Protected(SettingsFailure.Corrupt("Truncated settings", error))
    } catch (error: UTFDataFormatException) {
        SettingsLoad.Protected(SettingsFailure.Corrupt("Malformed settings text", error))
    } catch (error: IOException) {
        SettingsLoad.Protected(SettingsFailure.Read(error))
    } catch (error: SecurityException) {
        SettingsLoad.Protected(SettingsFailure.Read(error))
    }

    private fun decode(input: InputStream): SettingsRecord {
        val checksum = CRC32()
        val src = DataInputStream(CheckedInputStream(input, checksum))
        if (src.readInt() != MAGIC) throw SettingsFailure.Corrupt("Invalid settings header")
        val version = src.readInt()
        if (version > VERSION) throw SettingsFailure.NewerVersion(version)
        if (version < 1) throw SettingsFailure.Corrupt("Invalid settings version")
        val revision = if (version >= 3) src.readLong() else 0L
        if (revision < 0 || revision == Long.MAX_VALUE) throw SettingsFailure.Corrupt("Invalid revision")
        val snapshot = readSnapshot(src, version)
        if (version >= 3 && checksum.value.toInt() != src.readInt()) {
            throw SettingsFailure.Corrupt("Settings checksum mismatch")
        }
        if (src.read() != -1) throw SettingsFailure.Corrupt("Unexpected trailing settings")
        return SettingsRecord(revision, snapshot)
    }

    private fun DataInputStream.flag(): Boolean = when (readByte().toInt()) {
        0 -> false
        1 -> true
        else -> throw SettingsFailure.Corrupt("Invalid settings flag")
    }

    private fun readSnapshot(src: DataInputStream, version: Int): SettingsSnapshot.All =
        with(src) {
            val startup = SettingsSnapshot.Startup(
                autoStartOnBoot = flag(),
                autoStartRecording = flag(),
                autoOptimizeG2d = if (version >= 2) flag() else false,
            )
            val rawModelId = src.readUTF()
            val modelId = SettingsSnapshot.vehicleModels.firstOrNull { it.id == rawModelId }?.id
                ?: SettingsSnapshot.MODEL_GALAXY_A7
            val mapping = SettingsSnapshot.CameraMapping(
                front = src.readUTF().ifEmpty { "0" },
                back = src.readUTF().ifEmpty { "1" },
                left = src.readUTF().ifEmpty { "2" },
                right = src.readUTF().ifEmpty { "3" },
            )
            val resW = src.readInt().coerceAtLeast(0)
            val resH = src.readInt().coerceAtLeast(0)
            val rawMinutes = src.readInt()
            val minutes = if (rawMinutes in SettingsSnapshot.segmentMinuteOptions) rawMinutes
            else SettingsSnapshot.segmentMinuteOptions.first()
            val codec = parseCodec(src.readUTF())
            val recording = SettingsSnapshot.Recording(
                resolutionWidth = if (resW > 0 && resH > 0) resW else 0,
                resolutionHeight = if (resW > 0 && resH > 0) resH else 0,
                segmentMinutes = minutes,
                codec = codec,
            )

            val storage = SettingsSnapshot.Storage(
                location = src.readUTF().ifEmpty { "INTERNAL" },
                detectedUsbPath = readNullableString(src),
                customUsbPath = readNullableString(src),
                reservedGb = src.readInt().coerceIn(0, SettingsSnapshot.MAX_RESERVED_SPACE_GB),
            )

            val customKeyEnabled = src.flag()
            val rawButtonProp = src.readInt()
            val customKey = SettingsSnapshot.CustomKey(
                enabled = customKeyEnabled,
                buttonPropId = if (rawButtonProp > 0) rawButtonProp else SettingsSnapshot.DEFAULT_BUTTON_PROP_ID,
            )

            val mask = src.readInt()
            val targetCount = src.readInt()
            if (targetCount !in 0..MAX_TARGETS) throw SettingsFailure.Corrupt("Invalid avoidance target count")
            val targets = List(targetCount) { src.readUTF() }
            val avoidance = SettingsSnapshot.Avoidance(behaviorMask = mask, targets = targets)

            val bsEnabled = src.flag()
            val rawTurnProp = src.readInt()
            val bsCorrectionEnabled = src.flag()
            val rawMode = src.readUTF()
            val windowMode = if (rawMode == SettingsSnapshot.WINDOW_MODE_FLOATING_OVERLAY) {
                SettingsSnapshot.WINDOW_MODE_FLOATING_OVERLAY
            } else {
                SettingsSnapshot.WINDOW_MODE_SYSTEM_SMALL_WINDOW
            }
            val leftVal = src.readInt()
            val rightVal = src.readInt()
            val offVal = src.readInt()
            val hideDelay = src.readInt().coerceIn(
                SettingsSnapshot.MIN_HIDE_DELAY_SECONDS,
                SettingsSnapshot.MAX_HIDE_DELAY_SECONDS,
            )
            val leftCorrection = readCorrection(src)
            val rightCorrection = readCorrection(src)
            val leftOverlay = readOverlay(src)
            val rightOverlay = readOverlay(src)
            val secondaryDisplay = SettingsSnapshot.SecondaryDisplay(
                enabled = src.flag(),
                displayId = src.readInt(),
                rotation = Math.floorMod(src.readInt(), 360),
                x = src.readInt(),
                y = src.readInt(),
                width = src.readInt().coerceAtLeast(1),
                height = src.readInt().coerceAtLeast(1),
                showBorder = src.flag(),
            )
            val blindSpot = SettingsSnapshot.BlindSpot(
                enabled = bsEnabled,
                turnSignalPropId = if (rawTurnProp > 0) rawTurnProp else SettingsSnapshot.DEFAULT_TURN_SIGNAL_PROP_ID,
                correctionEnabled = bsCorrectionEnabled,
                windowMode = windowMode,
                leftValue = leftVal,
                rightValue = rightVal,
                offValue = offVal,
                hideDelaySeconds = hideDelay,
                leftCorrection = leftCorrection,
                rightCorrection = rightCorrection,
                leftOverlay = leftOverlay,
                rightOverlay = rightOverlay,
                secondaryDisplay = secondaryDisplay,
            )

            val fisheyeEnabled = src.flag()
            val previewParams = List(CAMERA_SLOT_COUNT) { i -> readFisheyeParams(src, FisheyeParams.defaultForIndex(i)) }
            val bsFisheyeEnabled = src.flag()
            val bsParams = List(CAMERA_SLOT_COUNT) { i -> readFisheyeParams(src, FisheyeParams.avm960ForIndex(i)) }
            val fisheye = SettingsSnapshot.Fisheye(
                enabled = fisheyeEnabled,
                params = previewParams,
                blindSpotEnabled = bsFisheyeEnabled,
                blindSpotParams = bsParams,
            )

            val exitActive = src.flag()
            val exitBoot = src.readInt()
            val exitGen = src.readLong()
            val tripBoot = src.readInt()
            if (exitGen < 0 || exitGen == Long.MAX_VALUE || exitBoot < -1 || tripBoot < -1) {
                throw SettingsFailure.Corrupt("Invalid lifecycle fence")
            }
            val tripWanted = when (src.readByte().toInt()) {
                -1 -> null
                0 -> false
                1 -> true
                else -> throw SettingsFailure.Corrupt("Invalid trip recording intent")
            }
            val runtime = SettingsSnapshot.RuntimeFence(
                manualExitActive = exitActive,
                manualExitBoot = exitBoot,
                manualExitGeneration = exitGen,
                tripBoot = tripBoot,
                tripRecordingWanted = tripWanted,
            )

            SettingsSnapshot.All(
                startup = startup,
                vehicle = SettingsSnapshot.VehicleSelection(modelId, mapping),
                recording = recording,
                storage = storage,
                customKey = customKey,
                avoidance = avoidance,
                blindSpot = blindSpot,
                fisheye = fisheye,
                runtime = runtime,
            )
        }

    internal fun parseCodec(value: String?): RecordingCodec =
        RecordingCodec.entries.firstOrNull { it.name == value } ?: RecordingCodec.AUTO

    private fun writeNullableString(out: DataOutputStream, value: String?) {
        val clean = value?.takeUnless { it.isBlank() }
        out.writeBoolean(clean != null)
        if (clean != null) out.writeUTF(clean)
    }

    private fun readNullableString(src: DataInputStream): String? =
        if (src.flag()) src.readUTF().takeUnless { it.isBlank() } else null

    private fun writeCorrection(out: DataOutputStream, value: BlindSpotCorrection) {
        out.writeFloat(value.scaleX)
        out.writeFloat(value.scaleY)
        out.writeFloat(value.translateX)
        out.writeFloat(value.translateY)
        out.writeFloat(value.rotation)
        out.writeBoolean(value.mirrorH)
        out.writeBoolean(value.mirrorV)
    }

    private fun readCorrection(src: DataInputStream): BlindSpotCorrection {
        val scaleX = finiteOr(src.readFloat(), 1f)
        val scaleY = finiteOr(src.readFloat(), 1f)
        val tx = finiteOr(src.readFloat(), 0f)
        val ty = finiteOr(src.readFloat(), 0f)
        val rot = finiteOr(src.readFloat(), 0f)
        return BlindSpotCorrection(
            scaleX = scaleX,
            scaleY = scaleY,
            translateX = tx,
            translateY = ty,
            rotation = rot,
            mirrorH = src.flag(),
            mirrorV = src.flag(),
        )
    }

    private fun writeOverlay(out: DataOutputStream, value: SettingsSnapshot.BlindSpotOverlay?) {
        out.writeBoolean(value != null)
        if (value != null) {
            out.writeInt(value.x)
            out.writeInt(value.y)
            out.writeInt(value.width)
            out.writeInt(value.height)
        }
    }

    private fun readOverlay(src: DataInputStream): SettingsSnapshot.BlindSpotOverlay? =
        if (!src.flag()) null
        else SettingsSnapshot.BlindSpotOverlay(src.readInt(), src.readInt(), src.readInt(), src.readInt())

    private fun writeFisheyeParams(out: DataOutputStream, p: FisheyeParams) {
        out.writeFloat(p.k1)
        out.writeFloat(p.k2)
        out.writeFloat(p.k3)
        out.writeFloat(p.k4)
        out.writeFloat(p.zoom.coerceAtLeast(0.1f))
        out.writeFloat(p.centerX)
        out.writeFloat(p.centerY)
        out.writeFloat(p.fx.coerceAtLeast(1f))
        out.writeFloat(p.fy.coerceAtLeast(1f))
        out.writeFloat(p.sourceWidth.coerceAtLeast(1f))
        out.writeFloat(p.sourceHeight.coerceAtLeast(1f))
    }

    private fun readFisheyeParams(src: DataInputStream, defaults: FisheyeParams): FisheyeParams = defaults.copy(
        k1 = finiteOr(src.readFloat(), defaults.k1),
        k2 = finiteOr(src.readFloat(), defaults.k2),
        k3 = finiteOr(src.readFloat(), defaults.k3),
        k4 = finiteOr(src.readFloat(), defaults.k4),
        zoom = finiteOr(src.readFloat(), defaults.zoom).coerceAtLeast(0.1f),
        centerX = finiteOr(src.readFloat(), defaults.centerX),
        centerY = finiteOr(src.readFloat(), defaults.centerY),
        fx = finiteOr(src.readFloat(), defaults.fx).coerceAtLeast(1f),
        fy = finiteOr(src.readFloat(), defaults.fy).coerceAtLeast(1f),
        sourceWidth = finiteOr(src.readFloat(), defaults.sourceWidth).coerceAtLeast(1f),
        sourceHeight = finiteOr(src.readFloat(), defaults.sourceHeight).coerceAtLeast(1f),
    )

    private fun finiteOr(value: Float, fallback: Float): Float = if (value.isFinite()) value else fallback
}
