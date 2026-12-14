package io.github.hyird.evcam.media

import android.graphics.Color
import android.graphics.SurfaceTexture
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Handler
import android.os.SystemClock
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.hyird.evcam.media.jni.GlesNative
import io.github.hyird.evcam.media.jni.NativeMetricsSnapshot
import io.github.hyird.evcam.media.jni.NativePlayback
import io.github.hyird.evcam.media.playback.PlaybackCacheMaintainer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class RecordingRotationTest {
    @Test fun bitrateChangesLiveWhileStorageWaitsForTheNextSegment() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "rotate-").toFile()
        fun directory(name: String) = File(root, "$name/EVCam_Video/recordings").apply { check(mkdirs()) }
        val first = directory("first")
        val second = directory("second")
        val handle = GlesNative.create()
        var input: SurfaceTexture? = null
        var surface: Surface? = null
        try {
            check(handle != 0L) { GlesNative.getLastError() }
            input = SurfaceTexture(GlesNative.createTexture(handle, 0))
            input.setDefaultBufferSize(160, 120)
            check(GlesNative.bindInput(handle, 0, input)) { GlesNative.getLastError() }
            input.setOnFrameAvailableListener({ GlesNative.signalFrame(handle, 0) }, Handler(GlesNative.frameLooper(handle)))
            val producer = Surface(input)
            surface = producer
            val listener = PlaybackCacheMaintainer.SegmentListener(context)
            val metrics = NativeMetricsSnapshot()
            fun start(reserve: Long) = GlesNative.startRecording(handle, first.path, 320, 240, 4_000_000, 30,
                1_000, 1_704_067_200_000L, reserve, "", false, listener)
            assertFalse(start(Long.MAX_VALUE))
            metrics.read(handle)
            assertTrue(metrics.storageFailed && !metrics.active)
            check(start(0)) { GlesNative.getLastError() }
            var number = 0
            fun feedUntil(done: () -> Boolean) {
                val deadline = SystemClock.elapsedRealtime() + 5_000
                do {
                    val canvas = producer.lockCanvas(null)
                    canvas.drawColor(if (number++ % 2 == 0) Color.GREEN else Color.BLUE)
                    producer.unlockCanvasAndPost(canvas)
                    SystemClock.sleep(32)
                    metrics.read(handle)
                    check(metrics.active && SystemClock.elapsedRealtime() < deadline) {
                        "${metrics.recording()}: ${GlesNative.getLastError()}"
                    }
                } while (!done())
            }
            feedUntil { metrics.recording().encodedSamples > 0 }
            val live = first.listFiles()!!.single { it.name.endsWith(".mp4.recording") }
            assertFalse(NativePlayback.setLocked(arrayOf(first.path), live.path.removeSuffix(".recording"), true))
            GlesNative.requestBitrate(handle, 2_000_000)
            feedUntil { metrics.recording().bitrate == 2_000_000 }
            assertEquals(0, metrics.recording().segmentIndex)
            GlesNative.configureNext(handle, second.path, 60_000, 0)
            assertTrue(GlesNative.usingDirectory(handle, first.path))
            assertFalse(GlesNative.usingDirectory(handle, second.path))
            feedUntil { metrics.recording().segmentIndex == 1 }
            assertTrue(GlesNative.usingDirectory(handle, second.path))
            assertEquals(2_000_000, metrics.recording().bitrate)
            check(GlesNative.stopRecording(handle, 2_000)) { GlesNative.getLastError() }
            for (directory in listOf(first, second)) {
                val segment = NativePlayback.scan(arrayOf(directory.path), photos = false).single()
                assertFalse(segment.locked)
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(segment.path)
                    val format = extractor.getTrackFormat(0)
                    assertEquals(320, format.getInteger(MediaFormat.KEY_WIDTH))
                    assertEquals(240, format.getInteger(MediaFormat.KEY_HEIGHT))
                    extractor.selectTrack(0)
                    assertEquals(0L, extractor.sampleTime)
                    assertTrue(extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                } finally {
                    extractor.release()
                }
            }
        } finally {
            input?.setOnFrameAvailableListener(null)
            if (handle != 0L) GlesNative.release(handle)
            surface?.release()
            input?.release()
            root.deleteRecursively()
        }
    }
}
