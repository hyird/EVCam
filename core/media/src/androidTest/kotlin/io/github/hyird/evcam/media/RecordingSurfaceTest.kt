package io.github.hyird.evcam.media

import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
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
import io.github.hyird.evcam.domain.settings.RecordingCodec
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import io.github.hyird.evcam.domain.storage.PlaybackIdentity
import io.github.hyird.evcam.media.jni.GlesNative
import io.github.hyird.evcam.media.jni.NativeCompositor
import io.github.hyird.evcam.media.jni.NativeMetricsSnapshot
import io.github.hyird.evcam.media.jni.NativePlayback
import io.github.hyird.evcam.media.playback.PlaybackImages
import io.github.hyird.evcam.media.playback.SegmentListener
import io.github.hyird.evcam.media.recording.EncodingProfile
import io.github.hyird.evcam.media.recording.EncodingProfiles
import io.github.hyird.evcam.media.recording.RecordingStage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Exercise the real AImageReader/AHardwareBuffer → EGLImage → MediaCodec → MP4 path without a four-camera HAL. */
@RunWith(AndroidJUnit4::class)
class RecordingSurfaceTest {
    private companion object { const val GOP_FRAMES = 30 }

    @Test fun invalidBlindSpotCalibrationIsRejectedWithoutPoisoningLaterUpdates() {
        val valid = SettingsSnapshot.Fisheye(enabled = true, blindSpotEnabled = true)
        val bad = valid.blindSpotParams.toMutableList()
        bad[bad.lastIndex] = bad.last().copy(fy = 0f)
        NativeCompositor().use { native ->
            check(native.isAvailable) { native.lastError() }
            assertFalse(native.configure(valid.copy(blindSpotParams = bad)))
            assertTrue(native.configure(valid))
        }
    }

    @Test fun changingInputKeepsPreviewLiveAndCaptureIntervalsIntact() {
        recordAndVerify(null)
    }

    @Test fun parallelAvcPreservesSyncAndTimeAcrossBothLaneReuses() {
        recordAndVerify(dualProfile(RecordingCodec.AVC))
    }

    @Test fun parallelHevcPreservesSyncAndTimeAcrossBothLaneReuses() {
        recordAndVerify(dualProfile(RecordingCodec.HEVC))
    }

    @Test fun parallelHevcKeepsThirtyFrameGroupsAtRateHint27() {
        recordAndVerify(dualProfile(RecordingCodec.HEVC, 27))
    }

    @Test fun parallelAvcKeepsThirtyFrameGroupsAtRateHint29() {
        recordAndVerify(dualProfile(RecordingCodec.AVC, 29))
    }

    private fun dualProfile(codec: RecordingCodec, rateHint: Int = 30): EncodingProfile {
        val profile = EncodingProfiles(320, 240, rateHint, codec).discover()
            .firstOrNull { it.dual && it.rateHint == rateHint }
        assumeTrue("No dual hardware candidate for $codec at 320×240 and $rateHint fps", profile != null)
        return requireNotNull(profile)
    }

    private fun recordAndVerify(profile: EncodingProfile?) {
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
        val surfaces = mutableListOf<Surface>()
        val handle = GlesNative.create()
        try {
            check(handle != 0L) { GlesNative.getLastError() }
            val metrics = NativeMetricsSnapshot()
            fun send(slot: Int, color: Int) {
                val surface = surfaces[slot]
                val canvas = surface.lockCanvas(null)
                canvas.drawColor(color)
                surface.unlockCanvasAndPost(canvas)
            }
            var lastPixel: Int? = null
            fun expectPreview(color: Int) {
                // Expiring the three static cameras can redraw the unchanged
                // top-left tile while a longer sequence is being recorded.
                val deadline = SystemClock.elapsedRealtime() + 3_000
                var pixel: Int?
                do {
                    pixel = colors.poll(deadline - SystemClock.elapsedRealtime(), TimeUnit.MILLISECONDS)
                } while (pixel != null && pixel == lastPixel)
                assertEquals(GlesNative.getLastError(), color, pixel)
                lastPixel = pixel
            }
            // Prime all slots before attaching a consumer, then vary only the top-left camera.
            val initial = intArrayOf(Color.BLUE, Color.GREEN, Color.BLUE, Color.YELLOW)
            for (i in initial.indices) {
                val surface = checkNotNull(GlesNative.createInputSurface(handle, i, 160, 120)) {
                    GlesNative.getLastError()
                }
                surfaces += surface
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
            val requested = profile ?: EncodingProfile(
                codecName = "", hevc = false, hardware = false, dual = false,
                width = 320, height = 240, rateHint = 60, bitrates = 2_000_000..2_000_000,
            )
            val published = mutableListOf<PlaybackIdentity?>()
            val listener = SegmentListener(1) { _, _, identity -> published += identity }
            val stage = GlesNative.startRecording(
                handle, output.absolutePath, requested, 60_000, 1_704_067_200_000L, 0, listener,
            )
            // Reported instance counts do not guarantee sufficient resources at runtime.
            if (profile != null) assumeTrue(GlesNative.getLastError(), stage != RecordingStage.CODEC)
            check(stage == RecordingStage.NONE) { "$stage: ${GlesNative.getLastError()}" }
            val captures = mutableListOf<Long>()
            val gaps = listOf(0L, 17L, 80L, 31L, 125L)
            // A → B → A → B, then stop with the last group incomplete.
            val intervals = if (profile == null) gaps else
                gaps + List(3 * GOP_FRAMES + 3 - gaps.size) { 30L + (it % 4) * 7L }
            for ((index, gap) in intervals.withIndex()) {
                // The device may run late. Compare to the actual latched timestamps, not these delays.
                SystemClock.sleep(gap)
                val color = if (index % 2 == 0) Color.RED else Color.GREEN
                send(0, color)
                expectPreview(color)
                captures += GlesNative.inputTimestamp(handle, 0)
                // A successful swap doesn't imply output, especially during codec startup.
                // Pace the single encoder at its backlog limit; allow the normal 250 ms
                // probe for codecs that need more input. Never skip a sample assertion.
                val deadline = SystemClock.elapsedRealtime() + 2_000
                var probeAt = Long.MAX_VALUE
                while (true) {
                    metrics.read(handle)
                    val stats = metrics.recording()
                    val now = SystemClock.elapsedRealtime()
                    if (stats.renderedFrames == captures.size.toLong()) {
                        if (requested.dual || index == intervals.lastIndex ||
                            stats.renderedFrames - stats.dequeuedSamples < 3 || now >= probeAt) break
                        if (probeAt == Long.MAX_VALUE) probeAt = now + 250
                    }
                    check(metrics.active && stats.droppedFrames == 0L && now < deadline) {
                        "$stats: ${GlesNative.recordingError(handle)}"
                    }
                    SystemClock.sleep(2)
                }
            }
            val result = runBlocking {
                GlesNative.stopRecording(handle, 2_000) {
                    send(0, Color.BLUE)
                    expectPreview(Color.BLUE)
                }
            }
            assertEquals(RecordingStage.NONE, result)
            val entry = NativePlayback.scan(arrayOf(output.absolutePath), photos = false).single()
            val file = File(entry.path)
            assertEquals(entry.identity, published.single())
            assertEquals(file, listener.latest)
            verifySamples(file, captures, profile)
            verifyMosaic(file)
            val jpeg = File(output, "${entry.key}.jpg")
            val stale = entry.identity.copy(directoryInode = entry.identity.directoryInode + 1)
            assertFalse(PlaybackImages.generateThumbnail(stale, ByteArray(320 * 180 * 4)))
            assertFalse(jpeg.exists())
            assertFalse(output.listFiles()!!.any { it.name.startsWith(".evcam-") })
            assertTrue(PlaybackImages.generateThumbnail(entry.identity))
            val thumbnail = BitmapFactory.decodeFile(jpeg.absolutePath)
            assertTrue(thumbnail.width > 0 && thumbnail.height > 0)
            thumbnail.recycle()
        } finally {
            surfaces.forEach(Surface::release)
            if (handle != 0L) GlesNative.release(handle)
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

    private fun verifySamples(file: File, captures: List<Long>, profile: EncodingProfile?) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val mime = if (profile?.hevc == true) "video/hevc" else "video/avc"
            assertEquals(mime, extractor.getTrackFormat(0).getString(MediaFormat.KEY_MIME))
            extractor.selectTrack(0)
            var lastUs = -1L
            var lastDurationUs = 0L
            for ((index, stamp) in captures.withIndex()) {
                val sync = extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                if (profile != null) {
                    assertEquals("sync at sample ${index + 1}", index % GOP_FRAMES == 0, sync)
                } else if (index == 0) {
                    assertTrue("missing initial sync", sync)
                }
                val expectedUs = (stamp - captures.first()) / 1000
                val actualUs = extractor.sampleTime
                assertTrue("missing or reordered sample $index", actualUs > lastUs)
                val durationUs = actualUs - lastUs
                // MPEG4Writer can coalesce adjacent durations by <100 us.
                // Only allow that adjustment when the stored durations agree
                // within a tick of the 90 kHz track clock.
                val coalesced = index >= 2 && abs(durationUs - lastDurationUs) <= 12
                val toleranceUs = if (coalesced) 100 + 25 else 25
                assertTrue("sample $index expected $expectedUs us, got $actualUs",
                    abs(expectedUs - actualUs) <= toleranceUs)
                lastDurationUs = durationUs
                lastUs = actualUs
                extractor.advance()
            }
            assertEquals(-1L, extractor.sampleTime)
        } finally {
            extractor.release()
        }
    }
}
