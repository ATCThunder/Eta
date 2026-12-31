package io.github.mangi.eta.agent.overlay

import android.app.Application
import android.view.KeyEvent
import android.view.View
import io.github.mangi.eta.agent.runtime.OverlayBackDispatcher
import io.github.mangi.eta.agent.runtime.OverlayBackPolicies
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.ui.app.PredictiveBackController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = Application::class)
class OverlayBackNavigationTest {
    @Test
    fun backPolicyUsesSystemDispatcherOnlyOnApi33Plus() {
        assertFalse(OverlayBackPolicies.shouldUseSystemBackDispatcher(31))
        assertFalse(OverlayBackPolicies.shouldUseSystemBackDispatcher(32))
        assertTrue(OverlayBackPolicies.shouldUseSystemBackDispatcher(33))
        assertTrue(OverlayBackPolicies.shouldUseSystemBackDispatcher(34))
    }

    @Test
    fun fallbackBackKeyConsumesDownAndTriggersOnUp() {
        assertTrue(OverlayBackPolicies.shouldConsumeFallbackBackKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        assertTrue(OverlayBackPolicies.shouldConsumeFallbackBackKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        assertFalse(OverlayBackPolicies.shouldConsumeFallbackBackKey(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP))
        assertFalse(OverlayBackPolicies.shouldTriggerFallbackBack(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        assertTrue(OverlayBackPolicies.shouldTriggerFallbackBack(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
    }

    @Test
    fun fallbackKeyListenerDismissesOnBackUpAndUnregisterStopsIt() {
        val view = View(RuntimeEnvironment.getApplication())
        var dismissed = 0
        val dispatcher = OverlayBackDispatcher(view, { dismissed++ }, sdkInt = 31)
        dispatcher.register()

        assertTrue(view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)))
        assertEquals(0, dismissed)
        assertTrue(view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK)))
        assertEquals(1, dismissed)

        dispatcher.unregister()
        assertFalse(view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK)))
        assertEquals(1, dismissed)
    }

    @Test
    fun predictiveBackSettingIsSkippedBelowApi33() {
        assertFalse(PredictiveBackController.supportsPredictiveBack(31))
        assertFalse(PredictiveBackController.supportsPredictiveBack(32))
        assertTrue(PredictiveBackController.supportsPredictiveBack(33))
        assertTrue(PredictiveBackController.supportsPredictiveBack(36))
    }

    @Test
    fun activeRunsWireRoundTripUsesAndroid12CompatibleBundleAccess() {
        val run = AgentRuntimeWire.ActiveRunSnapshot(
            runId = "run-1",
            conversationId = "assistant-conversation",
            phase = AgentRuntimeWire.RunPhase.Running,
            operation = AgentRuntimeWire.OP_CHAT,
            handoffSource = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
        )

        val restored = AgentRuntimeWire.activeRunsFromBundle(
            AgentRuntimeWire.activeRunsToBundle(listOf(run)),
        )

        assertEquals(listOf(run), restored)
    }

    @Test
    fun handoffBundleRoundTripUsesAndroid12CompatibleBundleAccess() {
        val handoff = AgentRuntimeWire.EntryHandoff(
            id = "eta_assistant_session:run-1",
            source = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
            payload = "{}",
            dismissEntrySurfaceOnForegroundOperation = true,
        )

        val restored = AgentRuntimeWire.entryHandoffFromBundle(AgentRuntimeWire.toBundle(handoff))

        assertEquals(handoff, restored)
    }
}
