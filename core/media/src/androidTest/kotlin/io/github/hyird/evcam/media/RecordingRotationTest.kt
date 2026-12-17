package io.github.hyird.evcam.media

import android.graphics.Color
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.hyird.evcam.media.jni.GlesNative
import io.github.hyird.evcam.media.jni.NativeMetricsSnapshot
import io.github.hyird.evcam.media.jni.NativePlayback
import io.github.hyird.evcam.media.playback.PlaybackCacheMaintainer
import io.github.hyird.evcam.media.recording.EncodingProfile
import io.github.hyird.evcam.media.recording.RecordingStage
import kotlinx.coroutines.runBlocking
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
        var surface: Surface? = null
        try {
            check(handle != 0L) { GlesNative.getLastError() }
            val producer = checkNotNull(GlesNative.createInputSurface(handle, 0, 160, 120)) {
                GlesNative.getLastError()
            }
            surface = producer
            val listener = PlaybackCacheMaintainer.SegmentListener(context)
            val metrics = NativeMetricsSnapshot()
            val profile = EncodingProfile(
                codecName = "", hevc = false, hardware = false, dual = false,
                width = 320, height = 240, rateHint = 30, bitrates = 2_000_000..4_000_000,
            )
            fun start(reserve: Long) = GlesNative.startRecording(
                handle, first.path, profile, 1_000, 1_704_067_200_000L, reserve, listener,
            )
            assertFalse(GlesNative.prepareStorage(first.path, 4_000_000, 1_000, Long.MAX_VALUE, 0, 0, null) { true })
            assertTrue(GlesNative.prepareStorage(first.path, 4_000_000, 1_000, 0, 0, 0, null, null))
            var number = 0
            fun feedUntil(done: () -> Boolean) {
                val deadline = SystemClock.elapsedRealtime() + 5_000
                do {
                    val canvas = producer.lockCanvas(null)
                    canvas.drawColor(if (number++ % 2 == 0) Color.GREEN else Color.BLUE)
                    producer.unlockCanvasAndPost(canvas)
                    SystemClock.sleep(32)
                    metrics.read(handle)
                    if (done()) return
                    check(metrics.active && SystemClock.elapsedRealtime() < deadline) {
                        "${metrics.recording()}: ${GlesNative.recordingError(handle)}"
                    }
                } while (true)
            }
            // Free space may have changed since preparation. The muxer must still
            // refuse the first file and preserve the storage fault through EOS.
            check(start(Long.MAX_VALUE) == RecordingStage.NONE) { GlesNative.getLastError() }
            feedUntil { !metrics.active }
            assertEquals(RecordingStage.PREPARE, metrics.fault)
            assertEquals(RecordingStage.PREPARE, runBlocking { GlesNative.stopRecording(handle, 2_000) {} })
            assertTrue(first.listFiles()!!.isEmpty())
            // A rejected start must report this attempt, not the previous writer's PREPARE failure.
            assertEquals(RecordingStage.CONFIGURATION, start(-1))
            check(start(0) == RecordingStage.NONE) { GlesNative.getLastError() }
            metrics.read(handle)
            assertEquals(-1L, metrics.recording().writeLagMs)
            feedUntil { metrics.recording().writtenSamples > 0 }
            assertEquals(RecordingStage.NONE, metrics.fault)
            assertTrue(metrics.recording().dequeuedSamples >= metrics.recording().writtenSamples)
            // The following segment may already have an empty staging pair.
            val live = first.listFiles()!!.single {
                it.name.endsWith(".mp4.recording") && File(it.path + ".idx").length() > 0
            }
            assertTrue(NativePlayback.scan(arrayOf(first.path), false, arrayOf(live.path.removeSuffix(".recording"))).isEmpty())
            GlesNative.requestBitrate(handle, 2_000_000)
            feedUntil { metrics.recording().bitrate == 2_000_000 }
            assertEquals(0, metrics.recording().segmentIndex)
            val destination = 0x1_0000_0001L
            GlesNative.configureNext(handle, second.path, 60_000, 0, destination)
            metrics.read(handle)
            assertEquals(0L, metrics.destinationId)
            feedUntil { metrics.recording().segmentIndex == 1 }
            assertEquals(destination, metrics.destinationId)
            // The file starts at zero again, but write lag must stay on the session timeline.
            feedUntil { metrics.recording().writeLagMs in 0L..499L }
            assertEquals(2_000_000, metrics.recording().bitrate)
            assertEquals(RecordingStage.NONE, runBlocking { GlesNative.stopRecording(handle, 2_000) {} })
            for (directory in listOf(first, second)) {
                assertFalse(directory.listFiles()!!.any { it.name.endsWith(".recording") || it.name.endsWith(".recording.idx") })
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
            surface?.release()
            if (handle != 0L) GlesNative.release(handle)
            root.deleteRecursively()
        }
    }
}
