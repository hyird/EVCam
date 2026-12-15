package io.github.hyird.evcam.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.view.View.MeasureSpec
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.hyird.evcam.media.recording.RecordingWatermark
import io.github.hyird.evcam.media.recording.TimeWatermark
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class TimeWatermarkTest {
    @Test fun sameResolutionAlignsRecordedDigitsWithThePreviewTextView() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val time = 1_704_067_200_000L
        for ((width, height) in listOf(1920 to 1536, 1280 to 720, 1080 to 1920)) {
            val style = TimeWatermark.Layout(width, height)
            val actual = renderBakedAtlas(width, height, style, TimeWatermark.format(time))
            val preview = Bitmap.createBitmap(actual.width, actual.height, Bitmap.Config.ARGB_8888)
            instrumentation.runOnMainSync {
                val view = TextView(instrumentation.targetContext)
                style.applyStyle(view)
                view.text = TimeWatermark.format(time)
                view.measure(MeasureSpec.makeMeasureSpec(style.labelWidth, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(style.lineHeight, MeasureSpec.EXACTLY))
                view.layout(0, 0, style.labelWidth, style.lineHeight)
                val canvas = Canvas(preview)
                canvas.translate(style.left.toFloat(), style.top.toFloat())
                view.draw(canvas)
            }
            val expected = inkBounds(preview)
            val recorded = inkBounds(actual)
            assertTrue("Empty or clipped watermark at ${width}x$height",
                !expected.isEmpty && !recorded.isEmpty && recorded.right < actual.width && recorded.bottom < actual.height)
            assertTrue("Preview $expected vs recording $recorded at ${width}x$height",
                abs(expected.left - recorded.left) <= 1 && abs(expected.right - recorded.right) <= 1 &&
                    abs(expected.top - recorded.top) <= 1 && abs(expected.bottom - recorded.bottom) <= 1)
        }
    }

    private fun renderBakedAtlas(width: Int, height: Int, style: TimeWatermark.Layout, text: String): Bitmap {
        val metrics = FloatArray(RecordingWatermark.METRIC_COUNT)
        val atlas = RecordingWatermark.bakeAtlas(width, height, metrics)
        val out = Bitmap.createBitmap(style.left + style.labelWidth, style.top + style.lineHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val cellHeight = metrics[0]
        val spaceAdvance = metrics[1]
        val padX = metrics[2]
        var penX = metrics[3]
        val top = metrics[4]
        for (ch in text) {
            if (ch == ' ') {
                penX += spaceAdvance
                continue
            }
            val glyph = RecordingWatermark.GLYPHS.indexOf(ch)
            assertTrue("Unexpected watermark glyph '$ch'", glyph >= 0)
            val base = RecordingWatermark.HEADER_METRICS + glyph * 3
            val u0 = metrics[base]
            val u1 = metrics[base + 1]
            val advance = metrics[base + 2]
            val src = Rect((u0 * atlas.width).roundToInt(), 0, (u1 * atlas.width).roundToInt(), atlas.height)
            val dst = RectF(penX - padX, top, penX + advance + padX, top + cellHeight)
            canvas.drawBitmap(atlas, src, dst, null)
            penX += advance
        }
        atlas.recycle()
        return out
    }

    private fun inkBounds(bitmap: Bitmap): Rect {
        val bounds = Rect()
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        for (index in pixels.indices) {
            if (Color.alpha(pixels[index]) < 128) continue
            val x = index % bitmap.width
            val y = index / bitmap.width
            bounds.union(x, y, x + 1, y + 1)
        }
        return bounds
    }
}
