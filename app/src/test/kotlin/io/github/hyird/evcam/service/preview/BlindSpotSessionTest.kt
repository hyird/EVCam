package io.github.hyird.evcam.service.preview

import io.github.hyird.evcam.domain.settings.BlindSpotCorrection
import io.github.hyird.evcam.domain.settings.SettingsSnapshot.SecondaryDisplay
import io.github.hyird.evcam.service.preview.PreviewOutput.PRIMARY
import io.github.hyird.evcam.service.preview.PreviewOutput.SECONDARY
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BlindSpotSessionTest {
    private val display = SecondaryDisplay(enabled = true, displayId = 7)
    private val left = BlindSpotSession(1L, 1L, "left", 2, BlindSpotCorrection(scaleX = 1.2f), false, display)
    private val right = left.copy(sessionId = 2L, side = "right", cameraIndex = 3, correction = BlindSpotCorrection(mirrorH = true))
    private val commands = Outputs()
    private val leases = PreviewLeaseManager(commands)

    @Test
    fun switchWhileSurfaceIsMissingAndActivityLaunchPendingUsesLatestLensOnBothDisplays() {
        leases.present(left)
        val secondary = leases.openSecondary()
        val initial = checkNotNull(secondary.surfaceAvailable("holder"))
        initial.close()
        leases.present(right)
        val updated = right.copy(correction = BlindSpotCorrection(rotation = 15f), secondary = display.copy(rotation = 90))
        leases.present(updated)
        secondary.surfaceAvailable("holder")
        val activity = openActivity(left)
        activity.surfaceAvailable("texture")
        assertEquals(mapOf(3 to Destination("texture", updated.correction, 0)), commands.primary)
        assertEquals(mapOf(3 to Destination("holder", updated.correction, 90)), commands.secondary)
    }

    @Test
    fun rotationAndRecreationAfterHotSwitchKeepNewSideAndDiscardOldGeneration() {
        leases.present(left)
        val secondary = leases.openSecondary()
        val first = checkNotNull(secondary.surfaceAvailable("same holder"))
        leases.present(right)
        assertEquals(mapOf(3 to Destination("same holder", right.correction, 0)), commands.secondary)
        val rotated = right.copy(secondary = display.copy(rotation = 180))
        leases.present(rotated)
        assertEquals(mapOf(3 to Destination("same holder", right.correction, 180)), commands.secondary)
        first.close()
        assertTrue(commands.secondary.isEmpty())
        secondary.surfaceAvailable("same holder")
        first.close()
        val adjusted = rotated.copy(correction = BlindSpotCorrection(rotation = 8f, mirrorV = true))
        leases.present(adjusted)
        assertEquals(mapOf(3 to Destination("same holder", adjusted.correction, 180)), commands.secondary)
    }

    @Test
    fun replacingDisplayAndActivityRetiresCallbacksEvenWhenIndexAndSurfaceAreReused() {
        leases.present(left)
        val oldActivity = openActivity(left)
        val oldTexture = checkNotNull(oldActivity.surfaceAvailable("texture"))
        val oldDisplay = leases.openSecondary()
        val oldHolder = checkNotNull(oldDisplay.surfaceAvailable("holder"))
        val moved = left.copy(secondary = display.copy(displayId = 8, rotation = 270))
        leases.present(moved)
        assertTrue(commands.secondary.isEmpty())
        val activity = openActivity(moved)
        activity.surfaceAvailable("texture")
        leases.openSecondary().surfaceAvailable("holder")
        val adjusted = moved.copy(correction = BlindSpotCorrection(scaleX = 1.4f))
        leases.present(adjusted)
        oldHolder.close()
        oldTexture.close()
        oldActivity.dismiss(left.sessionId)
        oldActivity.surfaceAvailable("stale texture")
        oldDisplay.surfaceAvailable("stale holder")
        assertNull(oldActivity.target.value)
        assertEquals(mapOf(2 to Destination("texture", adjusted.correction, 0)), commands.primary)
        assertEquals(mapOf(2 to Destination("holder", adjusted.correction, 270)), commands.secondary)
        activity.dismiss(adjusted.sessionId)
        assertTrue(commands.primary.isEmpty())
        assertTrue(commands.secondary.isEmpty())
    }

    @Test
    fun cancelledLaunchAndStaleDismissalCannotReplaceOrCloseLaterWindow() {
        leases.present(left)
        leases.present(null)
        assertNull(leases.openPrimary(BlindSpotWindowRequest(left.windowId), false, leases::clear))
        val fresh = right.copy(windowId = 3L, sessionId = 3L)
        leases.present(fresh)
        val activity = openActivity(fresh)
        activity.surfaceAvailable("new")
        assertNull(leases.openPrimary(BlindSpotWindowRequest(left.windowId), false, leases::clear))
        val switched = left.copy(windowId = fresh.windowId, sessionId = 4L)
        leases.present(switched)
        activity.dismiss(fresh.sessionId)
        assertEquals(mapOf(2 to Destination("new", switched.correction, 0)), commands.primary)
        val floating = switched.copy(windowId = 5L, sessionId = 5L, floating = true)
        leases.present(floating)
        assertTrue(commands.primary.isEmpty())
        val overlay = checkNotNull(leases.openPrimary(BlindSpotWindowRequest(floating.windowId), true, leases::clear))
        overlay.surfaceAvailable("overlay")
        activity.dismiss(switched.sessionId)
        assertNull(leases.openPrimary(BlindSpotWindowRequest(floating.windowId), false, leases::clear))
        assertEquals(mapOf(2 to Destination("overlay", switched.correction, 0)), commands.primary)
    }

    @Test
    fun blindSpotPreemptsFisheyeBeforeAnySurfaceAndOldCallbacksCannotStealItBack() {
        val fisheye = checkNotNull(leases.openFisheye(0))
        val old = checkNotNull(fisheye.surfaceAvailable("fisheye"))
        leases.present(left)
        assertTrue(commands.primary.isEmpty())
        assertNull(leases.openFisheye(0))
        val activity = openActivity(left)
        val texture = checkNotNull(activity.surfaceAvailable("blind spot"))
        old.close()
        fisheye.surfaceAvailable("late fisheye")
        leases.closeFisheye()
        assertEquals(mapOf(2 to Destination("blind spot", left.correction, 0)), commands.primary)
        leases.clear()
        checkNotNull(leases.openFisheye(2)).surfaceAvailable("new fisheye")
        texture.close()
        activity.surfaceAvailable("late blind spot")
        activity.dismiss(left.sessionId)
        assertEquals(mapOf(2 to Destination("new fisheye", null, 0)), commands.primary)
    }

    @Test
    fun failedSwitchNeverSendsCorrectionToOldLensAndRecreationCanRecover() {
        leases.present(left)
        val output = leases.openSecondary()
        output.surfaceAvailable("first")
        commands.rejectAttach = true
        leases.present(right)
        val updated = right.copy(correction = BlindSpotCorrection(rotation = -10f))
        leases.present(updated)
        assertTrue(commands.secondary.isEmpty())
        commands.rejectAttach = false
        output.surfaceAvailable("recovered")
        assertEquals(mapOf(3 to Destination("recovered", updated.correction, 0)), commands.secondary)
        leases.present(updated.copy(secondary = null))
        output.surfaceAvailable("after disable")
        assertTrue(commands.secondary.isEmpty())
    }

    @Test
    fun oldTurnOffCannotCancelNewSideOrDismissItsPreview() = runTest {
        val requests = BlindSpotRequests(this) { side ->
            leases.present(when (side) { "left" -> left; "right" -> right; else -> null })
        }
        requests.preview("left")
        requests.turnOn("right", waitForUi = true)
        requests.hidePreview()
        requests.turnOff("left", delayMs = 1000)
        advanceUntilIdle()
        assertEquals(right, leases.session)
        requests.turnOff("right", delayMs = 1000)
        advanceTimeBy(500)
        requests.preview("left")
        requests.turnOff("right", delayMs = 1000)
        advanceUntilIdle()
        assertEquals(left, leases.session)
        requests.hidePreview()
        assertNull(leases.session)
    }

    @Test
    fun cancellationDuringUiHideDoesNotReopenAndMatchingOffStillClosesAfterDebounce() = runTest {
        val visible = mutableListOf<String?>()
        val requests = BlindSpotRequests(this) { visible.add(it) }
        requests.turnOn("left", waitForUi = true)
        requests.turnOff("left", delayMs = 1000)
        requests.turnOn("right", waitForUi = true)
        requests.hide()
        advanceUntilIdle()
        assertTrue(visible.isEmpty())
        requests.turnOn("right", waitForUi = false)
        requests.turnOff("right", delayMs = 1000)
        advanceTimeBy(500)
        requests.turnOn("right", waitForUi = false)
        advanceUntilIdle()
        assertEquals(listOf("right"), visible)
        requests.turnOff("right", delayMs = 1000)
        requests.turnOff("left", delayMs = 1000)
        advanceUntilIdle()
        assertEquals(listOf("right", null), visible)
    }

    @Test
    fun delayedBinderFromBeforeActivityRecreationCannotDisplaceCurrentSurface() {
        leases.present(left)
        val delayed = BlindSpotWindowRequest(left.windowId)
        val current = openActivity(left)
        current.surfaceAvailable("current")
        assertNull(leases.openPrimary(delayed, false, leases::clear))
        leases.present(right)
        assertEquals(mapOf(3 to Destination("current", right.correction, 0)), commands.primary)
    }

    private fun openActivity(target: BlindSpotSession) =
        checkNotNull(leases.openPrimary(BlindSpotWindowRequest(target.windowId), false, leases::clear))

    private data class Destination(val surface: String, val correction: BlindSpotCorrection?, val rotation: Int)

    /** Keep every commanded slot, so attaching a new index cannot mask a leaked previous one. */
    private class Outputs : PreviewCommands<String> {
        val primary = mutableMapOf<Int, Destination>()
        val secondary = mutableMapOf<Int, Destination>()
        var rejectAttach = false

        private fun slots(output: PreviewOutput) = when (output) {
            PRIMARY -> primary
            SECONDARY -> secondary
        }

        override fun attach(output: PreviewOutput, lens: PreviewLens, surface: String): Boolean {
            if (rejectAttach) return false
            slots(output)[lens.index] = Destination(surface, lens.correction, lens.rotation)
            return true
        }

        override fun correct(output: PreviewOutput, index: Int, correction: BlindSpotCorrection): Boolean {
            val previous = slots(output).getValue(index)
            slots(output)[index] = previous.copy(correction = correction)
            return true
        }

        override fun detach(output: PreviewOutput, index: Int) {
            slots(output).remove(index)
        }
    }
}
