package io.github.hyird.evcam.media.recording

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import kotlin.math.ceil

/** Bakes a fixed glyph atlas once per recording so per-second updates need no JNI or texture uploads. */
internal object RecordingWatermark {
    internal const val GLYPHS = "0123456789年月日:"
    internal const val HEADER_METRICS = 5
    internal const val METRIC_COUNT = HEADER_METRICS + GLYPHS.length * 3
    private const val PAD_X = 3f
    private const val SLOT_GAP = 8

    @JvmStatic
    fun bakeAtlas(width: Int, height: Int, metrics: FloatArray): Bitmap {
        val layout = TimeWatermark.Layout(width, height)
        val paint = layout.paint
        // Match the preview TextView's centered line including the font's top and bottom padding.
        val baseline = paint.fontMetricsInt.let {
            (layout.lineHeight - (it.bottom - it.top)) / 2 - it.top
        }.toFloat()
        val cellHeight = layout.lineHeight.coerceAtLeast(1)
        val advances = FloatArray(GLYPHS.length) { i -> paint.measureText(GLYPHS, i, i + 1) }
        val atlasWidth = advances.sumOf { ceil(it.toDouble()).toInt() + SLOT_GAP }.coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(atlasWidth, cellHeight, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(bitmap)

        metrics[0] = cellHeight.toFloat()
        metrics[1] = paint.measureText(" ")
        metrics[2] = PAD_X
        metrics[3] = layout.left.toFloat()
        metrics[4] = layout.top.toFloat()
        var cursor = 0f
        for (i in GLYPHS.indices) {
            val advance = advances[i]
            canvas.drawText(GLYPHS, i, i + 1, cursor + PAD_X, baseline, paint)
            val drawWidth = advance + 2f * PAD_X
            val base = HEADER_METRICS + i * 3
            metrics[base] = cursor / atlasWidth
            metrics[base + 1] = (cursor + drawWidth) / atlasWidth
            metrics[base + 2] = advance
            cursor += ceil(advance) + SLOT_GAP
        }
        return bitmap
    }
}
