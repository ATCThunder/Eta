package io.github.mangi.eta.agent.voice

import io.github.mangi.eta.agent.runtime.AgentConversationIdentity
import io.github.mangi.eta.agent.runtime.archive.AgentExternalArchivePayload
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.agent.voice.ui.EtaVoicePhase
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.UserMessageUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EtaAssistantOverlayCompatibilityTest {
    @Test
    fun entryAvailabilityReportsPermissionAndUnsupportedStates() {
        assertEquals(
            AssistantOverlayEntryAvailability.READY,
            assistantOverlayEntryAvailability(
                sdkInt = 31,
                hasOverlayPermission = true,
                hasWindowManager = true,
            ),
        )
        assertEquals(
            AssistantOverlayEntryAvailability.UNSUPPORTED,
            assistantOverlayEntryAvailability(
                sdkInt = 30,
                hasOverlayPermission = true,
                hasWindowManager = true,
            ),
        )
        assertEquals(
            AssistantOverlayEntryAvailability.PERMISSION_MISSING,
            assistantOverlayEntryAvailability(
                sdkInt = 31,
                hasOverlayPermission = false,
                hasWindowManager = true,
            ),
        )
        assertEquals(
            AssistantOverlayEntryAvailability.WINDOW_UNAVAILABLE,
            assistantOverlayEntryAvailability(
                sdkInt = 31,
                hasOverlayPermission = true,
                hasWindowManager = false,
            ),
        )
    }

    @Test
    fun speechIsGatedOffOnAndroid12CorePath() {
        assertFalse(supportsAssistantOverlaySpeech(31))
        assertFalse(supportsAssistantOverlaySpeech(32))
        assertFalse(supportsAssistantOverlaySpeech(33))
        assertTrue(supportsAssistantOverlaySpeech(34))
        assertTrue(supportsAssistantOverlaySpeech(36))
    }

    @Test
    fun overlayPhaseTransitionsReachErrorOnFailureAndResetForNextTurn() {
        assertEquals(
            EtaVoicePhase.ERROR,
            assistantOverlayPhaseAfterEvent(EtaVoicePhase.PROCESSING, AgentEvent.RunFailed("stopped")),
        )
        assertEquals(
            EtaVoicePhase.PROCESSING,
            assistantOverlayPhaseAfterEvent(
                EtaVoicePhase.PROCESSING,
                AgentEvent.AssistantBlockDelta(1, AgentEvent.AssistantBlockKind.TEXT, 0, 2, "ok"),
            ),
        )
        assertEquals(EtaVoicePhase.READY, assistantOverlayPhaseAfterResult(ok = true))
        assertEquals(EtaVoicePhase.ERROR, assistantOverlayPhaseAfterResult(ok = false))
    }

    @Test
    fun conversationHandoffRequiresIdleRunAndAssistantReply() {
        val user = UserMessageUi(id = "user-1", content = "hello")
        val blankReply = AgentMessageUi(id = "assistant-1", content = " ")
        val answer = AgentMessageUi(id = "assistant-1", content = "hi")

        assertFalse(assistantOverlayCanOpenConversation(false, emptyList()))
        assertFalse(assistantOverlayCanOpenConversation(false, listOf(user)))
        assertFalse(assistantOverlayCanOpenConversation(false, listOf(user, blankReply)))
        assertTrue(assistantOverlayCanOpenConversation(false, listOf(user, answer)))
        assertFalse(assistantOverlayCanOpenConversation(true, listOf(user, answer)))
    }

    @Test
    fun handoffKeepsStableVoiceConversationIdentityAcrossRuns() {
        val key = "eta_assistant_session-1"
        val first = buildAssistantOverlayHandoff(key, runId = "run-1", prompt = "hello")
        val second = buildAssistantOverlayHandoff(key, runId = "run-2", prompt = "follow up")

        assertEquals(AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE, first.source)
        assertTrue(first.dismissEntrySurfaceOnForegroundOperation)
        assertEquals("$key:run-1", first.id)

        val payload = AgentExternalArchivePayload.from(first.payload)
        assertEquals(key, payload?.conversationKey)
        assertEquals("hello", payload?.userText)

        val firstConversationId = AgentConversationIdentity.fromHandoff(first, "run-1")
        val secondConversationId = AgentConversationIdentity.fromHandoff(second, "run-2")
        assertEquals(firstConversationId, secondConversationId)
        assertEquals(
            AgentConversationIdentity.archiveConversationId(AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE, key),
            firstConversationId,
        )
        assertTrue(firstConversationId.startsWith("assistant-"))

        val other = buildAssistantOverlayHandoff("eta_assistant_other", runId = "run-3", prompt = "other")
        assertNotEquals(
            firstConversationId,
            AgentConversationIdentity.fromHandoff(other, "run-3"),
        )
    }
}
