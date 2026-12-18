package io.github.hyird.evcam.media

import android.graphics.Color
import android.media.MediaExtractor
import android.os.SystemClock
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.hyird.evcam.media.jni.GlesNative
import io.github.hyird.evcam.media.jni.NativeMetricsSnapshot
import io.github.hyird.evcam.media.jni.NativePlayback
import io.github.hyird.evcam.media.playback.SegmentListener
import io.github.hyird.evcam.media.recording.EncodingProfile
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
        var surface: Surface? = null
        try {
            check(handle != 0L) { GlesNative.getLastError() }
            val producer = checkNotNull(GlesNative.createInputSurface(handle, 0, 160, 120)) {
                GlesNative.getLastError()
            }
            surface = producer
            var sessionId = 0L
            val published = mutableListOf<String>()
            fun startIn(target: File) {
                val profile = EncodingProfile(
                    codecName = "", hevc = false, hardware = false, dual = false,
                    width = 320, height = 240, rateHint = 30, bitrates = 2_000_000..2_000_000,
                )
                val stage = GlesNative.startRecording(
                    handle, target.absolutePath, profile, 60_000, 1_704_067_200_000L, 0,
                    SegmentListener(++sessionId) { path, _, _ -> published += path },
                )
                check(stage == RecordingStage.NONE) { "$stage: ${GlesNative.getLastError()}" }
                val metrics = NativeMetricsSnapshot()
                val deadline = SystemClock.elapsedRealtime() + 5_000
                var frame = 0
                do {
                    val canvas = producer.lockCanvas(null)
                    canvas.drawColor(if (frame++ % 2 == 0) Color.RED else Color.BLUE)
                    producer.unlockCanvasAndPost(canvas)
                    SystemClock.sleep(32)
                    metrics.read(handle)
                    check(SystemClock.elapsedRealtime() < deadline && metrics.active) { GlesNative.recordingError(handle) }
                } while (metrics.recording().writtenSamples < 4)
            }
            startIn(directory)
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
            assertEquals(final.path, published.single())
            val samples = timestamps(final)
            assertTrue(samples.size >= 4)
            val complete = final.readBytes()
            // Simulate a previously protected recording interrupted before publication.
            assertEquals(io.github.hyird.evcam.domain.storage.PlaybackEditResult.APPLIED,
                NativePlayback.setLocked(roots, NativePlayback.scan(roots, false, arrayOf(final.path)).single().identity, true))
            check(final.renameTo(live))
            File(live.path + ".idx").writeBytes(journal)
            // This complete file is no longer held by the writer. Even a recording
            // on another volume must defer its recovery until retirement.
            startIn(File(root, "other/EVCam_Video/recordings").apply { check(mkdirs()) })
            NativePlayback.recover(roots)
            assertTrue(live.isFile && !final.exists())
            assertArrayEquals(journal, File(live.path + ".idx").readBytes())
            assertEquals(RecordingStage.NONE, runBlocking { GlesNative.stopRecording(handle, 2_000) {} })
            assertEquals(2, published.size)
            assertTrue(published.last().startsWith(File(root, "other").path + "/"))
            val broken = File(directory, "20240201_000001.mp4.recording")
            val corrupt = File(directory, "20240201_000002.mp4.recording")
            val tail = File(directory, "20240201_000003.mp4.recording")
            val missingMovie = interruptedMdat(complete)
            broken.writeBytes(missingMovie)
            File(broken.path + ".idx").writeBytes(journal)
            // 曾在排他占位后断电，不能覆盖空文件或已有后缀，锁必须随重封装成片保留。
            val placeholder = File(broken.path.removeSuffix(".recording")).apply { check(createNewFile()) }
            val originalLock = File(placeholder.path + ".lock").apply { check(createNewFile()) }
            val occupied = File(directory, "20240201_000001_001.mp4.recording.idx").apply { writeBytes(journal) }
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
            assertFalse(live.exists() || File(live.path + ".idx").exists())
            assertArrayEquals(complete, final.readBytes())
            val id = entries.getValue(final.path).identity
            val locked = io.github.hyird.evcam.domain.storage.PlaybackEditResult.LOCKED
            val applied = io.github.hyird.evcam.domain.storage.PlaybackEditResult.APPLIED
            assertEquals(locked, NativePlayback.deleteVideo(roots, id))
            assertEquals(applied, NativePlayback.setLocked(roots, id, false))
            assertFalse(NativePlayback.scan(roots, false, arrayOf(final.path)).single().locked)
            assertEquals(applied, NativePlayback.setLocked(roots, id, true))
            assertEquals(locked, NativePlayback.deleteVideo(roots, id))
            assertEquals(applied, NativePlayback.setLocked(roots, id, false))
            assertEquals(applied, NativePlayback.deleteVideo(roots, id))

            val repaired = File(directory, "20240201_000001_002.mp4")
            assertTrue(entries.getValue(repaired.path).locked)
            assertEquals(locked, NativePlayback.deleteVideo(roots, entries.getValue(repaired.path).identity))
            assertTrue(placeholder.isFile && placeholder.length() == 0L && originalLock.isFile)
            assertArrayEquals(journal, occupied.readBytes())
            assertTimestamps(samples.dropLast(1), repaired)
            assertFalse(broken.exists() || File(broken.path + ".idx").exists())
            assertArrayEquals(damaged, corrupt.readBytes())
            assertArrayEquals(journal, File(corrupt.path + ".idx").readBytes())
            val remuxed = File(tail.path.removeSuffix(".recording"))
            assertTimestamps(samples, remuxed)
            assertFalse(remuxed.readBytes().contentEquals(complete + byteArrayOf(0, 0, 0)))

            // Re-entry may not overwrite a completed recording, even if a new
            // valid staging file has the exact same timestamp.
            val conflict = File(repaired.path + ".recording").apply { writeBytes(complete) }
            val conflictIndex = File(conflict.path + ".idx").apply { writeBytes(journal) }
            NativePlayback.recover(roots)
            assertTimestamps(samples.dropLast(1), repaired)
            assertArrayEquals(complete, conflict.readBytes())
            assertArrayEquals(journal, conflictIndex.readBytes())
            assertTrue(NativePlayback.scan(roots, false, arrayOf(repaired.path)).single().locked)
            assertFalse(directory.listFiles()!!.any { ".repair-" in it.name })
        } finally {
            surface?.release()
            if (handle != 0L) GlesNative.release(handle)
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
