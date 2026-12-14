package io.github.hyird.evcam.ui.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackLoadsTest {
    @Test fun explicitRefreshSurvivesCacheEventsWithoutReplayingEveryTap() {
        val scans = mutableListOf<PlaybackLoads.Request>()
        val loads = PlaybackLoads { scans.add(it) }
        loads.request(PlaybackMode.NORMAL, refresh = false)
        repeat(200) {
            loads.request(PlaybackMode.NORMAL, refresh = true)
            loads.request(PlaybackMode.NORMAL, refresh = false)
        }
        assertFalse(loads.finish(scans.single(), stale = false))
        repeat(200) { loads.request(PlaybackMode.NORMAL, refresh = true) }
        assertEquals(listOf(false, true), scans.map { it.refresh })
        assertTrue(loads.finish(scans.last(), stale = false))
    }

    @Test fun aStaleResultCannotOverwriteAnEditOrWinAfterStopAndRestart() {
        val scans = mutableListOf<PlaybackLoads.Request>()
        val loads = PlaybackLoads { scans.add(it) }
        loads.request(PlaybackMode.NORMAL, refresh = true)
        assertFalse(loads.finish(scans.single(), stale = true))
        val reread = scans.last()
        assertFalse(reread.refresh)
        loads.request(PlaybackMode.PHOTO, refresh = false)
        loads.cancel()
        loads.request(PlaybackMode.NORMAL, refresh = false)
        assertFalse(loads.finish(reread, stale = false))
        assertTrue(loads.finish(scans.last(), stale = false))
        assertEquals(List(3) { PlaybackMode.NORMAL }, scans.map { it.mode })
    }

    @Test fun newestTabReplacesQueuedScanAndOldRefreshDoesNotLeakAcrossModes() {
        val scans = mutableListOf<PlaybackLoads.Request>()
        val loads = PlaybackLoads { scans.add(it) }
        loads.request(PlaybackMode.NORMAL, false)
        loads.request(PlaybackMode.NORMAL, true)
        loads.request(PlaybackMode.PHOTO, false)
        assertFalse(loads.finish(scans.single(), stale = true))
        assertEquals(PlaybackMode.PHOTO, scans.last().mode)
        assertFalse(scans.last().refresh)
        assertTrue(loads.finish(scans.last(), stale = false))
    }

    @Test fun recycledHoldersDetachFromSharedDecodeAndPreviewOvertakesQueuedThumbnails() {
        val decoded = mutableListOf<String>()
        val delivered = mutableListOf<String>()
        val queue = PlaybackImageQueue<String, String>(parallelism = 1) { decoded.add(it) }
        queue.start()
        val recycled = queue.request("one", false) { delivered.add("old: $it") }
        queue.request("one", false) { delivered.add("visible: $it") }
        recycled?.invoke()
        queue.request("two", false) { delivered.add("two: $it") }
        queue.request("three", false) { delivered.add("three: $it") }?.invoke()
        queue.request("photo", true) { delivered.add("photo: $it") }
        assertEquals(listOf("one"), decoded)
        queue.finish("one", "frame")
        queue.finish("photo", null)
        queue.finish("two", "next")
        assertEquals(listOf("one", "photo", "two"), decoded)
        assertEquals(listOf("visible: frame", "photo: null", "two: next"), delivered)
    }

    @Test fun parallelDecodesCompleteOutOfOrderWithoutOverwritingReboundViews() {
        val decoded = mutableListOf<String>()
        val delivered = mutableListOf<String>()
        val queue = PlaybackImageQueue<String, String>(parallelism = 2) { decoded.add(it) }
        queue.start()
        val old = queue.request("one", false) { delivered.add("recycled: $it") }
        queue.request("two", false) { delivered.add("two: $it") }
        queue.request("three", false) { delivered.add("three: $it") }
        old?.invoke()
        queue.request("one", false) { delivered.add("new: $it") }
        assertEquals(listOf("one", "two"), decoded)
        queue.finish("two", "second")
        assertEquals(listOf("one", "two", "three"), decoded)
        queue.finish("three", "third")
        queue.finish("one", "first")
        assertEquals(listOf("two: second", "three: third", "new: first"), delivered)
    }

    @Test fun noImageIsDeliveredWhileStoppedOrAfterTeardown() {
        val decoded = mutableListOf<String>()
        val delivered = mutableListOf<String?>()
        val queue = PlaybackImageQueue<String, String>(parallelism = 1) { decoded.add(it) }
        queue.start()
        queue.request("one", false) { delivered.add(it) }
        queue.request("two", false) { delivered.add(it) }
        queue.request("three", false) { delivered.add(it) }
        queue.stop()
        queue.finish("one", "paused")
        assertTrue(delivered.isEmpty())
        assertEquals(listOf("one"), decoded)
        queue.start()
        queue.close()
        queue.finish("two", "closed")
        assertEquals(listOf("paused"), delivered)
        assertEquals(listOf("one", "two"), decoded)
    }
}
