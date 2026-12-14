package io.github.hyird.evcam.media.recording

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import kotlin.math.ceil

/** Constructed and drawn only by the native encoder thread. No timer or per-frame bitmap. */
internal class RecordingWatermark(width: Int, height: Int) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = minOf(height / 28f, width / 32f)
        setShadowLayer(2f, 0f, 1f, Color.BLACK)
    }
    private val baseline = 2f - paint.ascent()
    private val bitmap = Bitmap.createBitmap(
        ceil(paint.measureText("8888年88月88日 88:88:88")).toInt() + 6,
        ceil(baseline + paint.descent()).toInt() + 4,
        Bitmap.Config.ARGB_8888,
    )
    private val canvas = Canvas(bitmap)

    fun draw(wallMs: Long): Bitmap {
        bitmap.eraseColor(Color.TRANSPARENT)
        canvas.drawText(TimeWatermark.format(wallMs), 3f, baseline, paint)
        return bitmap
    }
}
