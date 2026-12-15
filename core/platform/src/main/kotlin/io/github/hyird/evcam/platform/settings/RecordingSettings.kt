package io.github.hyird.evcam.platform.settings

import android.content.Context
import android.util.Size
import io.github.hyird.evcam.domain.settings.RecordingCodec
import io.github.hyird.evcam.domain.settings.SettingsSnapshot

data class RecordingConfig(val size: Size, val segmentMinutes: Int, val codec: RecordingCodec) {
    val segmentDurationMs = segmentMinutes * 60_000L
}

object RecordingSettings {
    val segmentMinuteOptions = SettingsSnapshot.segmentMinuteOptions
    private val fallbackSize = Size(1280, 720)

    fun resolveConfig(settings: SettingsSnapshot.Recording, available: List<Size>): RecordingConfig {
        val size = if (settings.hasExplicitResolution) {
            Size(settings.resolutionWidth, settings.resolutionHeight)
        } else {
            available.firstOrNull() ?: fallbackSize
        }
        return RecordingConfig(size, settings.segmentMinutes, settings.codec)
    }

    fun explicitResolution(context: Context): Size? {
        val rec = SettingsStore.current(context).recording
        return if (rec.hasExplicitResolution) Size(rec.resolutionWidth, rec.resolutionHeight) else null
    }

    fun setResolution(context: Context, size: Size) {
        SettingsStore.update(context) {
            it.copy(recording = it.recording.copy(resolutionWidth = size.width, resolutionHeight = size.height))
        }
    }

    fun setCodec(context: Context, codec: RecordingCodec) {
        SettingsStore.update(context) {
            it.copy(recording = it.recording.copy(codec = codec))
        }
    }

    fun setSegmentMinutes(context: Context, value: Int) {
        require(value in segmentMinuteOptions)
        SettingsStore.update(context) {
            it.copy(recording = it.recording.copy(segmentMinutes = value))
        }
    }
}
