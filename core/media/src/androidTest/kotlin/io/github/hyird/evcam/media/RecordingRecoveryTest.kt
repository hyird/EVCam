package io.github.hyird.evcam.media

import android.graphics.Color
import android.graphics.SurfaceTexture
import android.media.MediaExtractor
import android.os.SystemClock
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.hyird.evcam.media.jni.GlesNative
import io.github.hyird.evcam.media.jni.NativeMetricsSnapshot
import io.github.hyird.evcam.media.jni.NativePlayback
import io.github.hyird.evcam.media.playback.PlaybackCacheMaintainer
import io.github.hyird.evcam.media.recording.RecordingStage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class RecordingRecoveryTest {
    @Test fun recoveredVideoRetainsProtectionAndOnlyCompleteSamples() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "recovery-").toFile()
        val directory = File(root, "EVCam_Video/recordings").apply { check(mkdirs()) }
        val roots = arrayOf(directory.absolutePath)
        val handle = GlesNative.create()
        var input: SurfaceTexture? = null
        var surface: Surface? = null
        try {
            check(handle != 0L) { GlesNative.getLastError() }
            input = SurfaceTexture(GlesNative.createTexture(handle, 0))
            input.setDefaultBufferSize(160, 120)
            check(GlesNative.bindInput(handle, 0, input)) { GlesNative.getLastError() }
            surface = Surface(input)
            check(GlesNative.startRecording(handle, directory.absolutePath, 320, 240, 2_000_000, 30,
                60_000, 1_704_067_200_000L, 0, "", false, PlaybackCacheMaintainer.SegmentListener(context))) {
                GlesNative.getLastError()
            }
            val metrics = NativeMetricsSnapshot()
            val deadline = SystemClock.elapsedRealtime() + 5_000
            var frame = 0
            do {
                val canvas = surface.lockCanvas(null)
                canvas.drawColor(if (frame++ % 2 == 0) Color.RED else Color.BLUE)
                surface.unlockCanvasAndPost(canvas)
                GlesNative.signalFrame(handle, 0)
                SystemClock.sleep(32)
                metrics.read(handle)
                check(SystemClock.elapsedRealtime() < deadline && metrics.active) { GlesNative.recordingError(handle) }
            } while (metrics.recording().writtenSamples < 4)
            val live = directory.listFiles()!!.single { it.name.endsWith(".mp4.recording") }
            val final = File(live.path.removeSuffix(".recording"))
            NativePlayback.recover(roots)
            assertTrue(live.isFile && !final.exists())

            // Keep the journal descriptor open across unlink so the fixture has
            // the writer's exact final sample hashes, including any drained EOS.
            val journal = RandomAccessFile(live.path + ".idx", "r").use { stream ->
                assertEquals(RecordingStage.NONE, runBlocking { GlesNative.stopRecording(handle, 2_000) {} })
                ByteArray(stream.length().toInt()).also { stream.readFully(it) }
            }
            val samples = timestamps(final)
            assertTrue(samples.size >= 4)
            val complete = final.readBytes()
            // Simulate a previously protected recording interrupted before publication.
            assertTrue(NativePlayback.setLocked(roots, final.path, true))
            check(final.renameTo(live))
            val broken = File(directory, "20240201_000001.mp4.recording")
            val corrupt = File(directory, "20240201_000002.mp4.recording")
            val tail = File(directory, "20240201_000003.mp4.recording")
            val missingMovie = interruptedMdat(complete)
            broken.writeBytes(missingMovie)
            File(broken.path + ".idx").writeBytes(journal)
            // The same index may not authorize mismatched sample bytes.
            val damaged = missingMovie.copyOf()
            val firstNal = ByteBuffer.wrap(damaged).getInt(0) + 16 + 4
            damaged[firstNal] = (damaged[firstNal].toInt() xor 1).toByte()
            corrupt.writeBytes(damaged)
            File(corrupt.path + ".idx").writeBytes(journal)
            // Readable samples plus an incomplete trailing box require remux,
            // not a rename of the malformed container.
            tail.writeBytes(complete + byteArrayOf(0, 0, 0))

            NativePlayback.recover(roots)
            val entries = NativePlayback.scan(roots, photos = false).associateBy { it.path }
            assertEquals(3, entries.size)
            assertTrue(entries.getValue(final.path).locked)
            assertFalse(live.exists())
            assertArrayEquals(complete, final.readBytes())
            assertFalse(NativePlayback.deleteVideo(roots, final.path))
            assertTrue(NativePlayback.setLocked(roots, final.path, false))
            assertFalse(NativePlayback.scan(roots, false, arrayOf(final.path)).single().locked)
            assertTrue(NativePlayback.setLocked(roots, final.path, true))
            assertFalse(NativePlayback.deleteVideo(roots, final.path))
            assertTrue(NativePlayback.setLocked(roots, final.path, false))
            assertTrue(NativePlayback.deleteVideo(roots, final.path))

            val repaired = File(broken.path.removeSuffix(".recording"))
            assertTimestamps(samples.dropLast(1), repaired)
            assertFalse(broken.exists() || File(broken.path + ".idx").exists())
            assertArrayEquals(damaged, corrupt.readBytes())
            assertArrayEquals(journal, File(corrupt.path + ".idx").readBytes())
            val remuxed = File(tail.path.removeSuffix(".recording"))
            assertTimestamps(samples, remuxed)
            assertFalse(remuxed.readBytes().contentEquals(complete + byteArrayOf(0, 0, 0)))

            // Re-entry may not overwrite a completed recording, even if a new
            // valid staging file has the exact same timestamp.
            broken.writeBytes(complete)
            NativePlayback.recover(roots)
            assertTimestamps(samples.dropLast(1), repaired)
            assertArrayEquals(complete, broken.readBytes())
        } finally {
            if (handle != 0L) GlesNative.release(handle)
            surface?.release()
            input?.release()
            root.deleteRecursively()
        }
    }

    private fun assertTimestamps(expected: List<Long>, video: File) {
        val actual = timestamps(video)
        assertEquals(expected.size, actual.size)
        for (i in actual.indices) {
            // Conversion through MP4's track time scale can round the last few microseconds.
            assertTrue("sample $i: ${actual[i]} instead of ${expected[i]}", abs(actual[i] - expected[i]) <= 25)
        }
    }

    private fun timestamps(file: File): List<Long> {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            extractor.selectTrack(0)
            assertTrue(extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
            val times = mutableListOf<Long>()
            while (extractor.sampleTime >= 0) {
                times += extractor.sampleTime
                if (!extractor.advance()) break
            }
            return times
        } finally {
            extractor.release()
        }
    }

    // Recreate a power cut before the Android muxer patches the extended mdat
    // size or emits moov. The last sample is missing its final payload byte.
    private fun interruptedMdat(movie: ByteArray): ByteArray {
        val data = ByteBuffer.wrap(movie)
        val ftyp = data.getInt(0)
        var offset = ftyp
        while (offset < movie.size) {
            val extended = data.getInt(offset) == 1
            val size = if (extended) data.getLong(offset + 8).toInt() else data.getInt(offset)
            val header = if (extended) 16 else 8
            check(size >= header && size <= movie.size - offset)
            if (data.getInt(offset + 4) == 0x6d646174) {
                val bytes = size - header - 1
                return ByteBuffer.allocate(ftyp + 16 + bytes)
                    .put(movie, 0, ftyp).putInt(1).putInt(0x6d646174).putLong(0L)
                    .put(movie, offset + header, bytes).array()
            }
            offset += size
        }
        error("no mdat")
    }
}
