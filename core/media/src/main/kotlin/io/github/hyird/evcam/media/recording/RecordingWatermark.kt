package io.github.hyird.evcam.media.recording

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import kotlin.math.ceil

/** Bakes a fixed glyph atlas once per recording so per-second updates need no JNI or texture uploads. */
internal object RecordingWatermark {
    private const val GLYPHS = "0123456789年月日:"
    private const val PAD_X = 3f
    private const val SLOT_GAP = 8

    @JvmStatic
    fun bakeAtlas(width: Int, height: Int, metrics: FloatArray): Bitmap {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = minOf(height / 28f, width / 32f)
            setShadowLayer(2f, 0f, 1f, Color.BLACK)
        }
        val baseline = 2f - paint.ascent()
        val cellHeight = (ceil(baseline + paint.descent()).toInt() + 4).coerceAtLeast(1)
        val advances = FloatArray(GLYPHS.length) { i -> paint.measureText(GLYPHS, i, i + 1) }
        val atlasWidth = advances.sumOf { ceil(it.toDouble()).toInt() + SLOT_GAP }.coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(atlasWidth, cellHeight, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(bitmap)

        metrics[0] = cellHeight.toFloat()
        metrics[1] = paint.measureText(" ")
        metrics[2] = PAD_X
        var cursor = 0f
        for (i in GLYPHS.indices) {
            val advance = advances[i]
            canvas.drawText(GLYPHS, i, i + 1, cursor + PAD_X, baseline, paint)
            val drawWidth = advance + 2f * PAD_X
            val base = 3 + i * 3
            metrics[base] = cursor / atlasWidth
            metrics[base + 1] = (cursor + drawWidth) / atlasWidth
            metrics[base + 2] = advance
            cursor += ceil(advance) + SLOT_GAP
        }
        return bitmap
    }
}
