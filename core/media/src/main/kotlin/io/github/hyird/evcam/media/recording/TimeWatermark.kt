package io.github.hyird.evcam.media.recording

import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.text.TextPaint
import android.util.TypedValue
import android.view.Gravity
import android.widget.TextView
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

object TimeWatermark {
    private const val NEXT_SECOND_MARGIN_MS = 20L
    private val formatter = DateTimeFormatter.ofPattern("yyyy年MM月dd日 HH:mm:ss", Locale.CHINA)

    fun format(wallClockMs: Long = System.currentTimeMillis()): String =
        formatter.format(Instant.ofEpochMilli(wallClockMs).atZone(ZoneId.systemDefault()))

    fun nextSecondDelayMs(nowMs: Long = System.currentTimeMillis()): Long =
        (1_000L - (nowMs % 1_000L) + NEXT_SECOND_MARGIN_MS).coerceIn(50L, 1_050L)

    /** 预览和录像按各自画布的像素尺寸排版。字体与边距只做等比缩放。 */
    class Layout(width: Int, height: Int) {
        private val scale = minOf(1f, width / 1920f, height / 1080f)
        val left = (50 * scale).roundToInt()
        val top = (40 * scale).roundToInt()
        val labelWidth = (500 * scale).roundToInt().coerceAtLeast(1)
        val lineHeight = (62 * scale).roundToInt().coerceAtLeast(1)
        internal val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.DEFAULT
            textSize = (38 * scale).roundToInt().coerceAtLeast(1).toFloat()
            letterSpacing = 0f
        }

        fun applyStyle(view: TextView) {
            view.setSingleLine(true)
            view.setHorizontallyScrolling(false)
            view.includeFontPadding = true
            // Match the atlas's primary font metrics even when 年月日 use a fallback font.
            view.setFallbackLineSpacing(false)
            if (Build.VERSION.SDK_INT >= 35) view.setLocalePreferredLineHeightForMinimumUsed(false)
            view.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            view.setPadding(0, 0, 0, 0)
            view.setTextColor(paint.color)
            view.setTextSize(TypedValue.COMPLEX_UNIT_PX, paint.textSize)
            view.typeface = paint.typeface
            view.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            view.letterSpacing = paint.letterSpacing
        }
    }
}
