package io.github.hyird.evcam.ui.playback

import io.github.hyird.evcam.domain.storage.PlaybackEditResult
import io.github.hyird.evcam.domain.storage.PlaybackIdentity
import io.github.hyird.evcam.domain.storage.PlaybackListEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackLoadsTest {
    private val original = PlaybackIdentity("/usb/20250101_020304.mp4", 2, 7, 2, 12, 42, 150, 123, 200, 234)

    private fun PlaybackScreen.show(identity: PlaybackIdentity, locked: Boolean = false): VideoGroup {
        val rows = PlaybackRows(listOf(PlaybackListEntry("20250101_020304", identity, locked = locked)), photos = false)
        loaded(PlaybackMode.NORMAL, rows)
        return rows.items.filterIsInstance<VideoGroup>().single()
    }

    @Test fun oldDialogAndRecycledRowCannotTargetReplacementWithSamePathSizeAndDisplayTimestamp() {
        for (replacement in listOf(original.copy(inode = 13), original.copy(directoryInode = 8),
            original.copy(modifiedNanos = 124), original.copy(changedNanos = 235))) {
            val screen = PlaybackScreen()
            val row = screen.show(original)
            screen.select(row)
            val old = screen.state.value.player!!.session
            screen.askDelete(old)
            val dialog = screen.state.value.confirmation!!
            val next = screen.show(replacement)
            assertNull(screen.state.value.player)
            assertNull(screen.state.value.confirmation)
            screen.select(row)
            assertNull(screen.state.value.player)
            screen.select(next)
            val active = screen.state.value.player!!.session
            screen.askDelete(active)
            val confirmed = screen.state.value.confirmation!!
            screen.cancelDelete(dialog)
            assertNull(screen.confirmDelete(dialog))
            assertEquals(replacement, screen.confirmDelete(confirmed)!!.target)
            assertNull(screen.confirmDelete(confirmed))
        }
    }

    @Test fun lockRefreshCancelsAPendingDeleteWithoutRestartingPlayback() {
        val screen = PlaybackScreen()
        screen.select(screen.show(original))
        val session = screen.state.value.player!!.session
        screen.prepared(session)
        screen.askDelete(session)
        val request = screen.state.value.confirmation!!
        screen.show(original, locked = true)
        assertSame(session, screen.state.value.player!!.session)
        assertEquals(Transport.PAUSED, screen.state.value.player!!.transport)
        assertNull(screen.confirmDelete(request))
        screen.askDelete(session)
        assertNull(screen.state.value.confirmation)
        assertFalse(screen.toggleLock(session)!!.locked)
        assertNull(screen.snapshot(session, 1000))
    }

    @Test fun latePlayerAndEditCallbacksCannotChangeTheNextVisitEvenToTheSameRecording() {
        val screen = PlaybackScreen()
        val row = screen.show(original)
        screen.select(row)
        val old = screen.state.value.player!!.session
        screen.askDelete(old)
        val delete = screen.confirmDelete(screen.state.value.confirmation!!)!!
        screen.back()
        screen.select(row)
        val next = screen.state.value.player!!.session
        val edit = screen.toggleLock(next)!!
        screen.prepared(old)
        screen.completed(old)
        screen.failed(old)
        screen.finished(delete, PlaybackEditResult.APPLIED)
        assertSame(edit, screen.state.value.edit)
        assertSame(next, screen.state.value.player!!.session)
        assertEquals(Transport.PREPARING, screen.state.value.player!!.transport)
        assertNull(screen.state.value.notice)
        screen.finished(edit, PlaybackEditResult.STALE)
        assertNull(screen.state.value.player)
        assertNull(screen.state.value.edit)
    }

    @Test fun pauseWhilePreparingAndStopInvalidateAutoplayAndConfirmationButKeepThePosition() {
        val screen = PlaybackScreen()
        screen.select(screen.show(original))
        val old = screen.state.value.player!!.session
        screen.pause()
        screen.prepared(old)
        assertEquals(Transport.PAUSED, screen.state.value.player!!.transport)
        screen.askDelete(old)
        val dialog = screen.state.value.confirmation!!
        screen.stop(2400)
        screen.failed(old)
        assertNull(screen.confirmDelete(dialog))
        assertNull(screen.toggleLock(old))
        val reopened = screen.state.value.player!!
        assertEquals(2400, reopened.resumePosition)
        assertEquals(Transport.PAUSED, reopened.transport)
        screen.toggle(reopened.session)
        screen.completed(old)
        assertEquals(Transport.PLAYING, screen.state.value.player!!.transport)
        screen.completed(reopened.session)
        assertEquals(Transport.COMPLETED, screen.state.value.player!!.transport)
    }

    @Test fun failedDeletionKeepsLockedVideoButMissingVideoClosesAndReleasesEditing() {
        val screen = PlaybackScreen()
        screen.select(screen.show(original))
        val session = screen.state.value.player!!.session
        screen.askDelete(session)
        val first = screen.confirmDelete(screen.state.value.confirmation!!)!!
        screen.finished(first, PlaybackEditResult.LOCKED)
        assertSame(session, screen.state.value.player!!.session)
        screen.show(original, locked = true)
        val unlock = screen.toggleLock(session)!!
        screen.finished(unlock, PlaybackEditResult.MISSING)
        assertNull(screen.state.value.player)
        assertNull(screen.state.value.edit)
        screen.switchMode(PlaybackMode.PHOTO)
        screen.show(original)
        assertNull(screen.state.value.rows)
    }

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

    @Test fun pausedOverloadKeepsActiveSlotsAndPreviewButNotRecycledRecipients() {
        val decoded = mutableListOf<Int>()
        val shown = mutableListOf<Int>()
        val queue = PlaybackImageQueue<Int, Int>(parallelism = 2) { decoded += it }
        queue.start()
        val detach = queue.request(0, false) { error("recycled recipient") }
        queue.request(1, false) { shown += it!! }
        queue.stop()
        queue.finish(0, 0)
        queue.finish(1, 1)
        detach?.invoke()
        queue.request(2, true) { shown += it!! }
        for (key in 3..150) queue.request(key, false) { shown += it!! }
        assertEquals(listOf(0, 1), decoded)
        assertTrue(shown.isEmpty())
        queue.start()
        assertEquals(listOf(1), shown)
        assertEquals(2, decoded[2])
        queue.finish(2, 2)
        for (key in 3..150) if (key in decoded) queue.finish(key, key)
        assertEquals(listOf(1, 2), shown.take(2))
        assertFalse(3 in shown)
        assertEquals((shown[2]..150).toList(), shown.drop(2))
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
