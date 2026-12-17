package io.github.hyird.evcam.service.status

import io.github.hyird.evcam.domain.camera.CameraStatus
import io.github.hyird.evcam.domain.camera.RecordingPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StatusDeliveryTest {
    private val active = RecordingUiState(CameraStatus("0", RecordingPhase.RECORDING), wanted = true)
    private val seen = mutableListOf<RecordingUiState>()

    private fun TestScope.createDelivery(owner: CoroutineScope = this) = StatusDelivery(
        owner, active, intervalMs = 1_000L, now = { testScheduler.currentTime }, emit = { seen.add(it) },
    )

    private fun sample(text: String) = active.copy(camera = active.camera.copy(text = text))

    @Test
    fun burstsDeliverTheNewestSampleAtTheOriginalDeadlineEvenWhenTheProducerGoesQuiet() = runTest {
        val delivery = createDelivery()
        advanceTimeBy(100)
        delivery.offer(sample("1"))
        advanceTimeBy(800)
        delivery.offer(sample("2"))
        advanceTimeBy(100)
        assertTrue(seen.isEmpty())
        runCurrent()
        assertEquals(listOf(sample("2")), seen)
        delivery.offer(sample("2"))
        advanceTimeBy(2_000)
        assertEquals(listOf(sample("2")), seen)
    }

    @Test
    fun stoppingAndRestartingCannotReplayAStaleRecordingSample() = runTest {
        val delivery = createDelivery()
        delivery.offer(sample("old"))
        val stopping = active.copy(wanted = false)
        val idle = stopping.copy(camera = CameraStatus("未录制"))
        val restarting = idle.copy(wanted = true)
        val starting = restarting.copy(camera = CameraStatus("正在启动", RecordingPhase.STARTING))
        val recovering = starting.copy(camera = CameraStatus("重试", RecordingPhase.RECOVERING))
        val states = listOf(stopping, idle, restarting, starting, recovering, active)
        states.forEach(delivery::offer)
        assertEquals(states, seen)
        advanceTimeBy(2_000)
        assertEquals(states, seen)
        assertEquals("停止中", stopping.label)
        assertFalse(recovering.camera.recording)
        assertTrue(active.camera.recording)
    }

    @Test
    fun suspensionAndNoticeDoNotWaitForMetricsEvenWithoutPhaseChanges() = runTest {
        val delivery = createDelivery()
        val warning = active.copy(camera = active.camera.copy(notice = "存储空间不足"))
        val paused = warning.copy(suspended = true)
        val states = listOf(warning, paused, warning, active)
        states.forEach(delivery::offer)
        assertEquals(states, seen)
        assertEquals("录制暂停", paused.label)
    }

    @Test
    fun revertingCountersOrRemovingTheObserverCancelsThePendingRender() = runTest {
        val delivery = createDelivery()
        delivery.offer(sample("1"))
        delivery.offer(active)
        advanceTimeBy(1_001)
        assertTrue(seen.isEmpty())
        val replacement = createDelivery()
        replacement.offer(sample("2"))
        replacement.close()
        replacement.offer(active.copy(wanted = false))
        advanceTimeBy(1_001)
        assertTrue(seen.isEmpty())
    }

    @Test
    fun cancellingTheServiceScopeRetiresUndeliveredSamples() = runTest {
        val owner = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
        val delivery = createDelivery(owner)
        delivery.offer(sample("pending"))
        owner.cancel()
        advanceTimeBy(2_000)
        delivery.offer(active.copy(wanted = false))
        assertTrue(seen.isEmpty())
    }

    @Test
    fun notificationDeliveryThrottlesPreviewOnlyTransitions() = runTest {
        val delivery = StatusDelivery(
            this, active, intervalMs = 30_000L, now = { testScheduler.currentTime },
            emit = { seen.add(it) }, sameTransition = RecordingUiState::sameNotificationTransition,
        )
        val previewReady = active.copy(previewFrames = 1L, previewLease = 1L)
        val previewPaused = previewReady.copy(previewPaused = true)
        delivery.offer(previewReady)
        delivery.offer(previewPaused)
        assertTrue(seen.isEmpty())
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(listOf(previewPaused), seen)
    }
}
