package io.github.hyird.evcam.media.playback

import io.github.hyird.evcam.domain.storage.PlaybackIdentity
import io.github.hyird.evcam.domain.storage.PlaybackListEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class ThumbnailSchedulerTest {
    private fun video(name: String) = PlaybackIdentity("/usb/$name.mp4", 2, 7, 2, 12, 42, 150, 123, 200, 234)
    private fun task(id: PlaybackIdentity) = ThumbnailTask(id.path, id, byteArrayOf(42))
    private fun row(id: PlaybackIdentity, jpeg: Boolean = false) =
        PlaybackListEntry(id.path, id, if (jpeg) id.path.removeSuffix(".mp4") + ".jpg" else null)

    @Test fun floodIncludesInFlightSlotAndEvictedRowsDecodeOnlyOnDemand() = runTest {
        val library = mutableMapOf<String, PlaybackListEntry>()
        val captured = mutableListOf<String>()
        val decoded = mutableListOf<String>()
        val published = mutableListOf<String>()
        val queue = ThumbnailScheduler(this, StandardTestDispatcher(testScheduler), { false }, library::get,
            generate = { video, pixels ->
                if (pixels == null) decoded += video.path else captured += video.path
                library[video.path] = row(video, jpeg = true)
                true
            }, published = { published += it }, report = { throw it }, capacity = 3)
        val first = task(video("0"))
        val original = first.pixels
        library[first.path] = row(video("0"))
        queue.offer(first)
        val waiting = ArrayDeque<ThumbnailTask>()
        repeat(2_000) {
            val id = video("${it + 1}")
            library[id.path] = row(id)
            val next = task(id)
            queue.offer(next)
            waiting.addLast(next)
            if (waiting.size > 2) assertNull(waiting.removeFirst().pixels)
            assertSame(original, first.pixels)
        }
        testScheduler.runCurrent()
        assertEquals(listOf(first.path, video("1999").path, video("2000").path), captured)
        assertEquals(captured, published)
        assertTrue(decoded.isEmpty())
        assertNull(first.pixels)
        assertTrue(waiting.all { it.pixels == null })
        assertEquals(File("/usb/1.jpg"), queue.ensure(video("1")))
        assertEquals(File("/usb/1.jpg"), queue.ensure(video("1")))
        assertEquals(listOf(video("1").path), decoded)
    }

    @Test fun supersededCaptureAndStaleRowCannotSupplyAReplacementAtTheSamePath() = runTest {
        val old = video("one")
        val replacement = old.copy(directoryInode = 8, changedNanos = 235)
        var current = row(replacement)
        val updated = mutableListOf<String>()
        val next = task(replacement)
        val expected = next.pixels
        val queue = ThumbnailScheduler(this, StandardTestDispatcher(testScheduler), { false },
            lookup = { current.takeIf { entry -> entry.path == it } },
            generate = { id, pixels ->
                assertEquals(replacement, id)
                assertSame(expected, pixels)
                current = row(replacement, jpeg = true)
                true
            }, published = { updated += it }, report = { throw it })
        val running = task(old)
        val duplicate = task(old)
        queue.offer(running)
        queue.offer(duplicate)
        assertNull(duplicate.pixels)
        val displaced = task(old.copy(inode = 99))
        queue.offer(displaced)
        queue.offer(next)
        assertNull(displaced.pixels)
        testScheduler.runCurrent()
        assertNull(running.pixels)
        assertNull(next.pixels)
        assertEquals(listOf(replacement.path), updated)
        assertNull(queue.ensure(old))
        assertEquals(File("/usb/one.jpg"), queue.ensure(replacement))
    }

    @Test fun unverifiedPixelsAreDiscardedAndReplacementDuringDecodeCannotPublishAStaleResult() = runTest {
        val old = video("one")
        var current = row(old)
        val captured = ThumbnailTask(old.path, null, byteArrayOf(1))
        val queue = ThumbnailScheduler(this, StandardTestDispatcher(testScheduler), { false }, { current },
            generate = { id, pixels ->
                assertNull(pixels)
                current = row(id.copy(inode = 13), jpeg = true)
                true
            }, published = { error("stale row published") }, report = { throw it })
        queue.offer(captured)
        assertNull(captured.pixels)
        testScheduler.runCurrent()
        assertEquals(13L, current.identity.inode)
        assertNull(queue.ensure(old))
    }

    @Test fun decoderCancellationAndIoFailureReturnSlotsAndLaterMountCanRetrySameFile() = runTest {
        val videos = listOf(video("cancel"), video("fault"), video("ok"))
        val library = videos.associate { it.path to row(it) }.toMutableMap()
        val errors = mutableListOf<Exception>()
        val published = mutableListOf<String>()
        var mounted = false
        val queue = ThumbnailScheduler(this, StandardTestDispatcher(testScheduler), { false }, library::get,
            generate = { id, _ ->
                if (!mounted && id == videos[0]) throw CancellationException("cancelled")
                if (!mounted && id == videos[1]) throw IOException("removed")
                library[id.path] = row(id, jpeg = true)
                true
            }, published = { published += it }, report = { errors += it })
        val tasks = videos.map(::task)
        tasks.forEach(queue::offer)
        testScheduler.runCurrent()
        assertTrue(tasks.all { it.pixels == null })
        assertEquals(listOf(videos.last().path), published)
        assertEquals("removed", errors.single().message)
        mounted = true
        queue.offer(task(videos[1]))
        testScheduler.runCurrent()
        assertEquals(listOf(videos[2].path, videos[1].path), published)
        assertEquals(File("/usb/cancel.jpg"), queue.ensure(videos[0]))
    }

    @Test fun cancellationBeforeDispatchOrDuringRecordingDelayReleasesEntireBacklog() = runTest {
        for (beforeStart in listOf(true, false)) {
            val owner = Job()
            val queue = ThumbnailScheduler(CoroutineScope(coroutineContext + owner),
                StandardTestDispatcher(testScheduler), { true }, lookup = { error("unexpected lookup") },
                generate = { _, _ -> error("unexpected decode") }, published = { error("unexpected publish") },
                report = { throw it })
            val first = if (beforeStart) task(video("first")) else ThumbnailTask(video("first").path, null, null)
            val second = task(video("second"))
            queue.offer(first)
            queue.offer(second)
            if (!beforeStart) testScheduler.runCurrent()
            owner.cancel()
            testScheduler.runCurrent()
            assertNull(first.pixels)
            assertNull(second.pixels)
            val late = task(video("late"))
            queue.offer(late)
            assertNull(late.pixels)
        }
    }
}
