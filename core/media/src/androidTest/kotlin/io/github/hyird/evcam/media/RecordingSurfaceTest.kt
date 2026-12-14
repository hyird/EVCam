package io.github.hyird.evcam.media

import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.media.ImageReader
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.hyird.evcam.media.jni.GlesNative
import io.github.hyird.evcam.media.jni.NativeMetricsSnapshot
import io.github.hyird.evcam.media.jni.NativePlayback
import io.github.hyird.evcam.media.playback.PlaybackCacheMaintainer
import io.github.hyird.evcam.media.playback.PlaybackImages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Exercise the real SurfaceTexture → EGL → AVC → MP4 path without requiring a four-camera HAL. */
@RunWith(AndroidJUnit4::class)
class RecordingSurfaceTest {
    @Test fun changingInputKeepsPreviewLiveAndCaptureIntervalsIntact() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "capture-").toFile()
        val output = File(root, "EVCam_Video/recordings").apply { check(mkdirs()) }
        val preview = ImageReader.newInstance(320, 240, PixelFormat.RGBA_8888, 3)
        val colors = LinkedBlockingQueue<Int>()
        preview.setOnImageAvailableListener({ reader ->
            reader.acquireNextImage()?.use { image ->
                val plane = image.planes.first()
                val offset = plane.rowStride * 60 + plane.pixelStride * 80
                val pixels = plane.buffer
                colors.offer(Color.rgb(pixels[offset].toInt() and 255, pixels[offset + 1].toInt() and 255,
                    pixels[offset + 2].toInt() and 255))
            }
        }, Handler(Looper.getMainLooper()))
        val inputs = mutableListOf<SurfaceTexture>()
        val surfaces = mutableListOf<Surface>()
        val handle = GlesNative.create()
        try {
            check(handle != 0L) { GlesNative.getLastError() }
            val frameHandler = Handler(GlesNative.frameLooper(handle))
            val metrics = NativeMetricsSnapshot()
            fun send(slot: Int, color: Int) {
                val surface = surfaces[slot]
                val canvas = surface.lockCanvas(null)
                canvas.drawColor(color)
                surface.unlockCanvasAndPost(canvas)
            }
            fun expectPreview(color: Int) {
                val pixel = colors.poll(3, TimeUnit.SECONDS)
                assertEquals(GlesNative.getLastError(), color, pixel)
            }
            // Prime all slots before attaching a consumer, then vary only the top-left camera.
            val initial = intArrayOf(Color.BLUE, Color.GREEN, Color.BLUE, Color.YELLOW)
            for (i in initial.indices) {
                val input = SurfaceTexture(GlesNative.createTexture(handle, i))
                inputs += input
                input.setDefaultBufferSize(160, 120)
                check(GlesNative.bindInput(handle, i, input)) { GlesNative.getLastError() }
                input.setOnFrameAvailableListener({ GlesNative.signalFrame(handle, i) }, frameHandler)
                surfaces += Surface(input)
                send(i, initial[i])
            }
            val primingDeadline = SystemClock.elapsedRealtime() + 3_000
            while (true) {
                metrics.read(handle)
                if (metrics.onlineMask == 15) break
                check(SystemClock.elapsedRealtime() < primingDeadline) {
                    "Camera callbacks stalled, online=${metrics.onlineMask}: ${GlesNative.getLastError()}"
                }
                SystemClock.sleep(2)
            }
            check(GlesNative.setComposite(handle, preview.surface)) { GlesNative.getLastError() }
            expectPreview(Color.BLUE)
            check(GlesNative.startRecording(handle, output.absolutePath, 320, 240, 2_000_000, 60,
                60_000, 1_704_067_200_000L, 0, "", false, PlaybackCacheMaintainer.SegmentListener(context))) {
                GlesNative.getLastError()
            }
            val captures = mutableListOf<Long>()
            for ((index, gap) in listOf(0L, 17L, 80L, 31L, 125L).withIndex()) {
                // The device may run late. Compare to the actual latched timestamps, not these delays.
                SystemClock.sleep(gap)
                val color = if (index % 2 == 0) Color.RED else Color.GREEN
                send(0, color)
                expectPreview(color)
                captures += inputs.first().timestamp
                // Don't overwrite a pending image: this case tests timestamp fidelity, not saturation.
                val deadline = SystemClock.elapsedRealtime() + 2_000
                while (true) {
                    metrics.read(handle)
                    if (metrics.recording().renderedFrames == captures.size.toLong()) break
                    check(metrics.active && SystemClock.elapsedRealtime() < deadline) {
                        "${metrics.recording()}: ${GlesNative.getLastError()}"
                    }
                    SystemClock.sleep(2)
                }
            }
            check(GlesNative.stopRecording(handle, 2_000)) { GlesNative.getLastError() }
            send(0, Color.BLUE)
            expectPreview(Color.BLUE)
            val entry = NativePlayback.scan(arrayOf(output.absolutePath), photos = false).single()
            val file = File(entry.path)
            verifySamples(file, captures)
            verifyMosaic(file)
            assertTrue(PlaybackImages.generateThumbnail(file))
            val thumbnail = BitmapFactory.decodeFile(File(output, "${entry.key}.jpg").absolutePath)
            assertTrue(thumbnail.width > 0 && thumbnail.height > 0)
            thumbnail.recycle()
        } finally {
            inputs.forEach { it.setOnFrameAvailableListener(null) }
            if (handle != 0L) GlesNative.release(handle)
            surfaces.forEach(Surface::release)
            inputs.forEach(SurfaceTexture::release)
            preview.close()
            root.deleteRecursively()
        }
    }

    private fun verifyMosaic(file: File) {
        val retriever = MediaMetadataRetriever()
        val frame = try {
            retriever.setDataSource(file.path)
            requireNotNull(retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC))
        } finally {
            retriever.release()
        }
        try {
            // Lossy YUV conversion can shift the colors, but each tile must keep its own input.
            val expected = intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)
            for (i in expected.indices) {
                val actual = frame.getPixel(80 + 160 * (i % 2), 60 + 120 * (i / 2))
                val highBits = 0x808080
                assertEquals("wrong camera in tile $i", expected[i] and highBits, actual and highBits)
            }
            // A solid red input cannot produce the bright clock glyphs in the top-left corner.
            assertTrue("missing recording watermark", (0 until 36).any { y ->
                (0 until 150).any { x -> Color.green(frame.getPixel(x, y)) > 128 }
            })
        } finally {
            frame.recycle()
        }
    }

    private fun verifySamples(file: File, captures: List<Long>) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            assertEquals("video/avc", extractor.getTrackFormat(0).getString(MediaFormat.KEY_MIME))
            extractor.selectTrack(0)
            assertTrue(extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
            for (stamp in captures) {
                val expectedUs = (stamp - captures.first()) / 1000
                // MP4 rounds to the track's time scale.
                assertTrue("expected $expectedUs us, got ${extractor.sampleTime}",
                    abs(expectedUs - extractor.sampleTime) <= 25)
                extractor.advance()
            }
            assertEquals(-1L, extractor.sampleTime)
        } finally {
            extractor.release()
        }
    }
}
