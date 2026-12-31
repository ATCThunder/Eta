package io.github.mangi.eta.agent.runtime

import io.github.mangi.eta.agent.tool.AgentToolProfile
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRuntimeToolProfileTest {
    @Test
    fun coreRunToolsOnlyKeepConversationHistoryContext() {
        val names = AgentRuntimeRunExecutor.buildRunTools(
            mcpTools = JSONArray().put(schema("mcp_server_search")),
            subagentAllowed = true,
            includeHistoryTool = true,
            includeCharacterMemoryTools = true,
            includeScheduledManageTool = true,
            includeScheduledSelfRunTools = true,
            includeImageGenTool = true,
            toolProfile = AgentToolProfile.ANDROID12_CORE,
        ).names()

        assertEquals(setOf("conversation_history"), names)
    }

    @Test
    fun extendedRunToolsKeepExistingRunScopedTools() {
        val names = AgentRuntimeRunExecutor.buildRunTools(
            mcpTools = JSONArray().put(schema("mcp_server_search")),
            subagentAllowed = true,
            includeHistoryTool = true,
            includeCharacterMemoryTools = false,
            includeScheduledManageTool = true,
            includeScheduledSelfRunTools = false,
            includeImageGenTool = true,
            toolProfile = AgentToolProfile.HIGH_VERSION_EXTENDED,
        ).names()

        assertTrue("conversation_history" in names)
        assertTrue("mcp_server_search" in names)
        assertTrue("generate_image" in names)
        assertTrue("scheduled_tasks" in names)
        assertTrue(names.any { it.startsWith("subagent") })
        assertFalse("scheduled_task_report" in names)
    }

    private fun schema(name: String): org.json.JSONObject =
        org.json.JSONObject().put(
            "type",
            "function",
        ).put(
            "function",
            org.json.JSONObject()
                .put("name", name)
                .put("description", "test")
                .put("parameters", org.json.JSONObject().put("type", "object")),
        )

    private fun JSONArray.names(): Set<String> =
        (0 until length()).map { getJSONObject(it).getJSONObject("function").getString("name") }.toSet()
}
