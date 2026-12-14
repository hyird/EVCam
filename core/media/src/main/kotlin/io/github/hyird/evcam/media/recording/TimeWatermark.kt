package io.github.hyird.evcam.media.recording

import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.widget.TextView
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object TimeWatermark {
    private const val TEXT_SIZE_SP = 38f
    private const val NEXT_SECOND_MARGIN_MS = 20L
    private val formatter = DateTimeFormatter.ofPattern("yyyy年MM月dd日 HH:mm:ss", Locale.CHINA)

    fun format(wallClockMs: Long = System.currentTimeMillis()): String =
        formatter.format(Instant.ofEpochMilli(wallClockMs).atZone(ZoneId.systemDefault()))

    fun nextSecondDelayMs(nowMs: Long = System.currentTimeMillis()): Long =
        (1_000L - (nowMs % 1_000L) + NEXT_SECOND_MARGIN_MS).coerceIn(50L, 1_050L)

    fun applyStyle(view: TextView) {
        view.setSingleLine(true)
        view.includeFontPadding = true
        view.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        view.setPadding(0, 0, 0, 0)
        view.setTextColor(Color.WHITE)
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, TEXT_SIZE_SP)
        view.typeface = Typeface.DEFAULT
        view.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
        view.letterSpacing = 0f
    }
}
