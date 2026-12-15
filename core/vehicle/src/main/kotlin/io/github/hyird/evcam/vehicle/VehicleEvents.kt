package io.github.hyird.evcam.vehicle

import io.github.hyird.evcam.domain.settings.SettingsSnapshot.BlindSpot
import io.github.hyird.evcam.domain.settings.SettingsSnapshot.CustomKey

/** Only settings that change what we listen for belong in the subscription identity. */
internal data class VehicleInputs(val turn: Turn?, val button: Int?) {
    data class Turn(val property: Int, val left: Int, val right: Int, val off: Int)

    companion object {
        fun from(turnConfig: Turn?, buttonPropId: Int?): VehicleInputs? =
            if (turnConfig == null && buttonPropId == null) null else VehicleInputs(turnConfig, buttonPropId)

        fun from(blindSpot: BlindSpot, customKey: CustomKey): VehicleInputs? {
            val turn = if (blindSpot.enabled) {
                Turn(
                    property = blindSpot.turnSignalPropId,
                    left = blindSpot.leftValue,
                    right = blindSpot.rightValue,
                    off = blindSpot.offValue,
                )
            } else {
                null
            }
            val button = if (customKey.enabled) customKey.buttonPropId else null
            return from(turn, button)
        }
    }
}

internal enum class VehicleAction(val side: String? = null) {
    LEFT("left"), RIGHT("right"), OFF, KEY,
}

/** Worker-confined. Coalesce turn state, but never across a key action (the key can change the UI). */
internal class VehicleEvents {
    private var inputs: VehicleInputs? = null
    private var turn = VehicleAction.OFF
    private var pressed = false

    fun configure(next: VehicleInputs?) {
        if (inputs?.button != next?.button) pressed = false
        if (inputs?.turn != next?.turn) turn = VehicleAction.OFF
        inputs = next
    }

    // A snapshot after a transport failure can repeat a held key. Only the overlay needs clearing.
    fun disconnected(): Boolean {
        val wasOn = turn != VehicleAction.OFF
        turn = VehicleAction.OFF
        return wasOn
    }

    /** Decoder wire format: count followed by (event type, value, property/extra) triples. */
    fun accept(batch: IntArray): List<VehicleAction> {
        val config = inputs ?: return emptyList()
        val count = batch.firstOrNull() ?: return emptyList()
        if (count !in 1..(batch.size - 1) / 3) return emptyList()
        var actions: MutableList<VehicleAction>? = null
        var next = turn
        for (i in 0 until count) {
            val offset = 1 + 3 * i
            val value = batch[offset + 1]
            when (batch[offset]) {
                TURN_SIGNAL -> {
                    val mapping = config.turn ?: continue
                    val property = batch[offset + 2]
                    if (property != 0 && property != mapping.property) continue
                    next = when (value) {
                        mapping.left -> VehicleAction.LEFT
                        mapping.right -> VehicleAction.RIGHT
                        mapping.off -> VehicleAction.OFF
                        else -> continue
                    }
                }
                CUSTOM_KEY -> if (config.button != null) {
                    val wasPressed = pressed
                    pressed = value == LONG_PRESS
                    if (!pressed || wasPressed) continue
                    if (actions == null) actions = ArrayList(2)
                    if (next != turn) actions.add(next)
                    turn = next
                    actions.add(VehicleAction.KEY)
                }
            }
        }
        if (next != turn) {
            turn = next
            if (actions == null) return listOf(next)
            actions.add(next)
        }
        return actions ?: emptyList()
    }

    internal companion object {
        const val TURN_SIGNAL = 1
        const val CUSTOM_KEY = 5
        const val LONG_PRESS = 4
    }
}
