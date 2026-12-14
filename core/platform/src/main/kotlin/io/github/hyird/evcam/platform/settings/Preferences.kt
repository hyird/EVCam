package io.github.hyird.evcam.platform.settings

import android.content.Context
import android.content.SharedPreferences
import io.github.hyird.evcam.domain.camera.CAMERA_SLOT_COUNT
import io.github.hyird.evcam.domain.settings.FisheyeParams
import io.github.hyird.evcam.domain.settings.RecordingCodec

/** One private store. Each independently editable or resettable group owns its keys. */
internal object Preferences {
    private const val FILE = "evcam.settings"

    fun open(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    object Startup {
        const val ON_BOOT = "startup.on_boot"
        const val RECORD = "startup.record"
    }

    object Vehicle {
        const val MODEL = "vehicle.model"
        const val FRONT = "vehicle.custom.front"
        const val BACK = "vehicle.custom.back"
        const val LEFT = "vehicle.custom.left"
        const val RIGHT = "vehicle.custom.right"
    }

    object Recording {
        const val RESOLUTION = "recording.resolution"
        const val SEGMENT_MINUTES = "recording.segment_minutes"
        const val CODEC = "recording.video_codec"

        fun codec(value: String?): RecordingCodec =
            RecordingCodec.entries.firstOrNull { it.name == value } ?: RecordingCodec.AUTO
    }

    object Storage {
        const val LOCATION = "storage.location"
        const val DETECTED_USB_PATH = "storage.usb.detected_path"
        const val CUSTOM_USB_PATH = "storage.usb.custom_path"
        const val RESERVED_GB = "storage.reserved_gb"
    }

    object CustomKey {
        const val ENABLED = "custom_key.enabled"
        const val BUTTON_PROPERTY = "custom_key.button_property"
    }

    object Avoidance {
        const val EXIT_FOREGROUND = "avoidance.exit_foreground"
        const val STOP_RECORDING = "avoidance.stop_recording"
        const val HIDE_BLIND_SPOT = "avoidance.hide_blind_spot"
        fun target(activity: String) = "avoidance.target.$activity"
    }

    object BlindSpot {
        const val ENABLED = "blind_spot.enabled"
        const val SIGNAL_PROPERTY = "blind_spot.signal_property"
        const val WINDOW_MODE = "blind_spot.window_mode"
        const val HIDE_DELAY = "blind_spot.hide_delay_seconds"
        const val CORRECTION_ENABLED = "blind_spot.correction.enabled"
        private val left = Side("blind_spot.left")
        private val right = Side("blind_spot.right")

        fun side(name: String): Side = when (name) {
            "left" -> left
            "right" -> right
            else -> error("Unknown blind spot side: $name")
        }

        class Side(prefix: String) {
            val x = "$prefix.overlay.x"
            val y = "$prefix.overlay.y"
            val width = "$prefix.overlay.width"
            val height = "$prefix.overlay.height"
            val scaleX = "$prefix.correction.scale_x"
            val scaleY = "$prefix.correction.scale_y"
            val translateX = "$prefix.correction.translate_x"
            val translateY = "$prefix.correction.translate_y"
            val rotation = "$prefix.correction.rotation"
            val mirrorH = "$prefix.correction.mirror_h"
            val mirrorV = "$prefix.correction.mirror_v"

            inline fun resetCorrection(remove: (String) -> Unit) {
                remove(scaleX)
                remove(scaleY)
                remove(translateX)
                remove(translateY)
                remove(rotation)
                remove(mirrorH)
                remove(mirrorV)
            }
        }
    }

    object SecondaryDisplay {
        const val ENABLED = "blind_spot.secondary.enabled"
        const val ID = "blind_spot.secondary.display_id"
        const val ROTATION = "blind_spot.secondary.rotation"
        const val X = "blind_spot.secondary.x"
        const val Y = "blind_spot.secondary.y"
        const val WIDTH = "blind_spot.secondary.width"
        const val HEIGHT = "blind_spot.secondary.height"
        const val BORDER = "blind_spot.secondary.border"
    }

    object Fisheye {
        val preview = FisheyeProfile("fisheye.preview") { FisheyeParams.defaultForIndex(it) }
        val blindSpot = FisheyeProfile("fisheye.blind_spot") { FisheyeParams.avm960ForIndex(it) }
    }

    class FisheyeProfile(prefix: String, defaults: (Int) -> FisheyeParams) {
        val enabled = "$prefix.enabled"
        val cameras = List(CAMERA_SLOT_COUNT) { Calibration("$prefix.camera.$it", defaults(it)) }

        inline fun resetParams(remove: (String) -> Unit) {
            cameras.forEach { it.reset(remove) }
        }
    }

    class Calibration(prefix: String, private val defaults: FisheyeParams) {
        private val k1 = "$prefix.k1"
        private val k2 = "$prefix.k2"
        private val k3 = "$prefix.k3"
        private val k4 = "$prefix.k4"
        private val zoom = "$prefix.zoom"
        private val centerX = "$prefix.center_x"
        private val centerY = "$prefix.center_y"
        private val fx = "$prefix.fx"
        private val fy = "$prefix.fy"
        private val sourceWidth = "$prefix.source_width"
        private val sourceHeight = "$prefix.source_height"

        inline fun read(get: (String, Float) -> Float) = defaults.copy(
            k1 = get(k1, defaults.k1),
            k2 = get(k2, defaults.k2),
            k3 = get(k3, defaults.k3),
            k4 = get(k4, defaults.k4),
            zoom = get(zoom, defaults.zoom),
            centerX = get(centerX, defaults.centerX),
            centerY = get(centerY, defaults.centerY),
            fx = get(fx, defaults.fx),
            fy = get(fy, defaults.fy),
            sourceWidth = get(sourceWidth, defaults.sourceWidth),
            sourceHeight = get(sourceHeight, defaults.sourceHeight),
        )

        inline fun write(params: FisheyeParams, put: (String, Float) -> Unit) {
            put(k1, params.k1)
            put(k2, params.k2)
            put(k3, params.k3)
            put(k4, params.k4)
            put(zoom, params.zoom.coerceAtLeast(0.1f))
            put(centerX, params.centerX)
            put(centerY, params.centerY)
            put(fx, params.fx.coerceAtLeast(1f))
            put(fy, params.fy.coerceAtLeast(1f))
            put(sourceWidth, params.sourceWidth.coerceAtLeast(1f))
            put(sourceHeight, params.sourceHeight.coerceAtLeast(1f))
        }

        inline fun reset(remove: (String) -> Unit) {
            remove(k1)
            remove(k2)
            remove(k3)
            remove(k4)
            remove(zoom)
            remove(centerX)
            remove(centerY)
            remove(fx)
            remove(fy)
            remove(sourceWidth)
            remove(sourceHeight)
        }
    }
}
