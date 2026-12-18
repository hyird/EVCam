package io.github.hyird.evcam.media

import android.graphics.Color
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.hyird.evcam.domain.storage.PlaybackIdentity
import io.github.hyird.evcam.media.jni.ControlSubscription
import io.github.hyird.evcam.media.jni.GlesNative
import io.github.hyird.evcam.media.jni.NativeMetricsSnapshot
import io.github.hyird.evcam.media.jni.NativePlayback
import io.github.hyird.evcam.media.playback.SegmentListener
import io.github.hyird.evcam.media.recording.EncodingProfile
import io.github.hyird.evcam.media.recording.RecordingStage
import io.github.hyird.evcam.media.recording.SegmentPhase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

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
        var subscription: ControlSubscription? = null
        try {
            check(handle != 0L) { GlesNative.getLastError() }
            val producer = checkNotNull(GlesNative.createInputSurface(handle, 0, 160, 120)) {
                GlesNative.getLastError()
            }
            surface = producer
            val published = mutableListOf<PlaybackIdentity?>()
            var sessionId = 0x1_0000_0000L
            fun newListener() = SegmentListener(++sessionId) { _, _, identity -> published += identity }
            val metrics = NativeMetricsSnapshot()
            val wakes = Semaphore(0)
            subscription = checkNotNull(ControlSubscription.open(handle) { wakes.release() })
            val profile = EncodingProfile(
                codecName = "", hevc = false, hardware = false, dual = false,
                width = 320, height = 240, rateHint = 30, bitrates = 2_000_000..4_000_000,
            )
            fun start(reserve: Long, listener: SegmentListener) = GlesNative.startRecording(
                handle, first.path, profile, 1_000, 1_704_067_200_000L, reserve, listener,
            )
            assertFalse(GlesNative.prepareStorage(first.path, 4_000_000, 1_000, Long.MAX_VALUE, 0, 0, null) { true })
            assertTrue(GlesNative.prepareStorage(first.path, 4_000_000, 1_000, 0, 0, 0, null, null))
            var number = 0
            // Only rate and lag are sampled. Faults and segment starts must wake the subscriber.
            fun feedUntil(sample: Boolean = false, done: () -> Boolean) {
                val deadline = SystemClock.elapsedRealtime() + 5_000
                do {
                    val canvas = producer.lockCanvas(null)
                    canvas.drawColor(if (number++ % 2 == 0) Color.GREEN else Color.BLUE)
                    producer.unlockCanvasAndPost(canvas)
                    if (sample) SystemClock.sleep(32)
                    else if (!wakes.tryAcquire(32, TimeUnit.MILLISECONDS)) {
                        check(SystemClock.elapsedRealtime() < deadline) { "Missing native state change: ${GlesNative.getLastError()}" }
                        continue
                    }
                    metrics.read(handle)
                    if (done()) return
                    check(metrics.active && SystemClock.elapsedRealtime() < deadline) {
                        "${metrics.recording()}: ${GlesNative.recordingError(handle)}"
                    }
                } while (true)
            }
            // Free space may have changed since preparation. The muxer must still
            // refuse the first file and preserve the storage fault through EOS.
            val rejected = newListener()
            check(start(Long.MAX_VALUE, rejected) == RecordingStage.NONE) { GlesNative.getLastError() }
            feedUntil { !metrics.active }
            assertEquals(RecordingStage.PREPARE, metrics.fault)
            assertEquals(RecordingStage.PREPARE, runBlocking { GlesNative.stopRecording(handle, 2_000) {} })
            assertTrue(first.listFiles()!!.isEmpty())
            assertTrue(published.isEmpty())
            assertNull(rejected.failedDestination())
            val failed = requireNotNull(rejected.lastResult)
            assertEquals(rejected.sessionId, failed.sessionId)
            assertEquals(SegmentPhase.PREPARING, failed.phase)
            assertEquals(RecordingStage.PREPARE, failed.fault)
            // A rejected start must report this attempt, not the previous writer's PREPARE failure.
            assertEquals(RecordingStage.CONFIGURATION, start(-1, newListener()))
            assertEquals(RecordingStage.CONFIGURATION, start(0, rejected))
            val listener = newListener()
            check(start(0, listener) == RecordingStage.NONE) { GlesNative.getLastError() }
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
            feedUntil(sample = true) { metrics.recording().bitrate == 2_000_000 }
            assertEquals(0, metrics.recording().segmentIndex)
            val destination = 0x1_0000_0001L
            GlesNative.configureNext(handle, second.path, 60_000, 0, destination)
            metrics.read(handle)
            assertEquals(0L, metrics.destinationId)
            feedUntil { metrics.recording().segmentIndex == 1 }
            assertEquals(destination, metrics.destinationId)
            // The file starts at zero again, but write lag must stay on the session timeline.
            feedUntil(sample = true) { metrics.recording().writeLagMs in 0L..499L }
            assertEquals(2_000_000, metrics.recording().bitrate)
            assertEquals(RecordingStage.NONE, runBlocking { GlesNative.stopRecording(handle, 2_000) {} })
            val last = requireNotNull(listener.lastResult)
            assertEquals(listener.sessionId, last.sessionId)
            assertEquals(1L, last.segmentId)
            assertEquals(destination, last.destinationId)
            assertEquals(SegmentPhase.PUBLISHED, last.phase)
            assertNull(listener.failedDestination())
            assertEquals(2, published.size)
            for ((index, directory) in listOf(first, second).withIndex()) {
                assertFalse(directory.listFiles()!!.any { it.name.endsWith(".recording") || it.name.endsWith(".recording.idx") })
                val segment = NativePlayback.scan(arrayOf(directory.path), photos = false).single()
                assertEquals(segment.identity, published[index])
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

            // Rebind the same path between two opening syncs. The first file
            // must stay on its old directory, and only the new one may publish.
            published.clear()
            val rebound = newListener()
            check(start(0, rebound) == RecordingStage.NONE) { GlesNative.getLastError() }
            feedUntil { metrics.recording().writtenSamples > 0 }
            val detached = File(root, "detached")
            check(first.renameTo(detached) && first.mkdir())
            GlesNative.configureNext(handle, first.path, 60_000, 0, destination)
            feedUntil { !metrics.active }
            assertEquals(RecordingStage.PREVIOUS_DESTINATION, runBlocking { GlesNative.stopRecording(handle, 2_000) {} })
            assertEquals(0L, rebound.failedDestination())
            assertNull(rebound.failedDestination())
            val saved = NativePlayback.scan(arrayOf(first.path), photos = false).single()
            assertEquals(saved.identity, published.single())
            assertEquals(destination, rebound.lastResult?.destinationId)
            assertEquals(1L, rebound.lastResult?.segmentId)
            val retained = detached.listFiles()!!.single { it.name.endsWith(".mp4.recording") }
            assertTrue(retained.length() > 0 && File(retained.path + ".idx").length() > 0)
        } finally {
            subscription?.close()
            surface?.release()
            if (handle != 0L) GlesNative.release(handle)
            root.deleteRecursively()
        }
    }
}
