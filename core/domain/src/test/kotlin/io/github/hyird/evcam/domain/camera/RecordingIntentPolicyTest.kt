package io.github.hyird.evcam.domain.camera

import io.github.hyird.evcam.domain.settings.AvoidanceBehaviors
import io.github.hyird.evcam.domain.settings.SettingsSnapshot
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingIntentPolicyTest {
    private val overlayOnly = SettingsSnapshot.Avoidance(
        AvoidanceBehaviors.HIDE_BLIND_SPOT or AvoidanceBehaviors.EXIT_FOREGROUND, listOf("parking"),
    )
    private val stop = overlayOnly.copy(behaviorMask = AvoidanceBehaviors.STOP_RECORDING)

    @Test fun stopWhileSuspendedSurvivesWakeAndServiceRecreationWithinTheTrip() {
        val policy = RecordingIntentPolicy(automatic = true)
        policy.setConditions(true, null)
        assertTrue(policy.requested)
        policy.setConditions(true, stop)
        assertFalse(policy.requested)
        policy.toggle()
        policy.setConditions(false, null)
        policy.setConditions(true, null)
        assertFalse(policy.requested)
        val restarted = RecordingIntentPolicy(automatic = true, manualRequest = policy.manualRequest)
        restarted.setConditions(true, null)
        restarted.automatic = false
        restarted.automatic = true
        assertFalse(restarted.requested)
        restarted.toggle()
        assertTrue(restarted.requested)
    }

    @Test fun initialAutomaticRequestWaitsForDisplayAndActiveRules() {
        val policy = RecordingIntentPolicy(automatic = true)
        assertFalse(policy.requested)
        policy.setConditions(true, stop)
        assertFalse(policy.requested)
        policy.setConditions(true, overlayOnly)
        assertTrue(policy.requested)
        policy.setConditions(true, stop)
        assertFalse(policy.requested)
        policy.setConditions(false, null)
        assertFalse(policy.requested)
        policy.setConditions(true, null)
        assertTrue(policy.requested)
    }

    @Test fun startupOrRecoveryCanBeCancelledBeforeAnySuccessfulWrite() {
        val policy = RecordingIntentPolicy(automatic = false)
        policy.setConditions(true, null)
        policy.automatic = true
        assertTrue(policy.requested)
        policy.toggle()
        policy.automatic = true
        policy.setConditions(true, overlayOnly)
        assertFalse(policy.wanted)
        assertFalse(policy.requested)
    }

    @Test fun disablingAutoCancelsOnlyAutomaticRecording() {
        val policy = RecordingIntentPolicy(automatic = true)
        policy.setConditions(true, null)
        policy.automatic = false
        assertFalse(policy.requested)
        policy.setConditions(false, null)
        policy.toggle()
        assertTrue(policy.wanted)
        assertFalse(policy.requested)
        policy.automatic = true
        policy.automatic = false
        policy.setConditions(true, stop)
        assertFalse(policy.requested)
        policy.setConditions(true, overlayOnly)
        assertTrue(policy.requested)
    }
}
