package io.github.hyird.evcam.platform.settings

import android.content.Context
import android.util.Size
import io.github.hyird.evcam.domain.settings.RecordingCodec
import io.github.hyird.evcam.platform.settings.Preferences.Recording

data class RecordingConfig(val size: Size, val segmentMinutes: Int, val codec: RecordingCodec) {
    val segmentDurationMs = segmentMinutes * 60_000L
}

object RecordingSettings {
    val segmentMinuteOptions = listOf(1, 3, 5, 10)

    internal suspend fun config(context: Context, available: List<Size>?): RecordingConfig {
        val prefs = Preferences.open(context)
        // A temporarily missing camera must not change a resolution the user selected.
        val saved = prefs.getString(Recording.RESOLUTION, null)
        val size = if (saved != null) Size.parseSize(saved)
            else (available ?: loadResolutionOptions(context)).firstOrNull() ?: Size(1280, 720)
        return RecordingConfig(size, prefs.getInt(Recording.SEGMENT_MINUTES, segmentMinuteOptions.first()),
            Recording.codec(prefs.getString(Recording.CODEC, null)))
    }

    suspend fun loadResolutionOptions(context: Context): List<Size> =
        CameraCapabilityResolver.loadSurfaceTextureSizes(context)

    fun setResolution(context: Context, size: Size) {
        Preferences.open(context).edit().putString(Recording.RESOLUTION, size.toString()).apply()
    }

    fun setCodec(context: Context, codec: RecordingCodec) {
        Preferences.open(context).edit().putString(Recording.CODEC, codec.name).apply()
    }

    fun setSegmentMinutes(context: Context, value: Int) {
        require(value in segmentMinuteOptions)
        Preferences.open(context).edit().putInt(Recording.SEGMENT_MINUTES, value).apply()
    }
}
