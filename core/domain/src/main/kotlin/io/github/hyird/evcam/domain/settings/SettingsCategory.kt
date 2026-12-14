package io.github.hyird.evcam.domain.settings

/** The service applies each change at the appropriate camera or recording boundary. */
enum class SettingsCategory {
    FISHEYE, BLIND_SPOT, CUSTOM_KEY, AVOIDANCE,
    STARTUP, VEHICLE, RECORDING, STORAGE,
}
