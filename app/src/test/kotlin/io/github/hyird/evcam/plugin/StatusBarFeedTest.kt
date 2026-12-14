package io.github.hyird.evcam.plugin

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StatusBarFeedTest {
    private val active = StatusBarSnapshot(1_000L, true, true, "录制中", "")
    private val seen = mutableListOf<StatusBarSnapshot?>()

    private fun TestScope.createFeed() = StatusBarFeed(StandardTestDispatcher(testScheduler)) {
        active.postedNs + testScheduler.currentTime * 1_000_000L
    }

    @Test
    fun lateOrBurstPostsCannotReplaceTheLatestNoticeOrRestoreRecordingAfterStop() = runTest {
        val feed = createFeed()
        val retry = StatusBarSnapshot(2_000L, false, true, "重试中", "未找到存储设备")
        val idle = StatusBarSnapshot(3_000L, false, false, "未录制", "")
        feed.observe { seen.add(it) }
        feed.accept(active)
        feed.accept(retry)
        feed.accept(active)
        runCurrent()
        assertEquals(listOf(null, retry), seen)
        feed.accept(idle)
        feed.accept(retry)
        runCurrent()
        assertEquals(listOf(null, retry, idle), seen)
        feed.close()
    }

    @Test
    fun freshSamplesRenewVisibleRecordingAndExpiredPostsCannotReviveIt() = runTest {
        val feed = createFeed()
        feed.accept(active)
        feed.observe { seen.add(it) }
        val interval = StatusBarContract.METRICS_INTERVAL_MS
        advanceTimeBy(interval)
        val fresh = StatusBarSnapshot(active.postedNs + interval * 1_000_000L, true, true, "录制中", "已改用内部存储")
        feed.accept(fresh)
        runCurrent()
        advanceTimeBy(fresh.remainingMs(fresh.postedNs))
        assertEquals(listOf(active, fresh), seen)
        runCurrent()
        assertNull(seen.last())
        feed.accept(active)
        runCurrent()
        assertEquals(listOf(active, fresh, null), seen)
        feed.close()
    }

    @Test
    fun dismissedDialogsReceiveNeitherQueuedRendersNorExpiryAndReopenAgainstTheLatestTime() = runTest {
        val feed = createFeed()
        feed.accept(active)
        feed.observe { seen.add(it) }
        feed.accept(StatusBarSnapshot(2_000L, true, true, "录制中", "已改用内部存储"))
        feed.observe(null)
        advanceTimeBy(active.remainingMs(active.postedNs) + 1_000L)
        assertEquals(listOf(active), seen)
        feed.observe { seen.add(it) }
        assertEquals(listOf(active, null), seen)
        val idle = StatusBarSnapshot(3_000L, false, false, "未录制", "")
        feed.accept(idle)
        runCurrent()
        assertSame(idle, seen.last())
        feed.close()
    }

    @Test
    fun teardownCannotReplayAnOldCallbackIntoAReplacementDialog() = runTest {
        val feed = createFeed()
        feed.observe { seen.add(it) }
        feed.accept(active)
        feed.close()
        seen.clear()
        feed.observe { seen.add(it) }
        feed.accept(StatusBarSnapshot(3_000L, false, false, "未录制", ""))
        runCurrent()
        assertTrue(seen.isEmpty())
    }
}
