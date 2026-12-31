package io.github.mangi.eta.agent.tool

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.core.AgentLogger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentLocalToolsProfileTest {
    @Test
    fun coreProfileNeverInitializesUnmigratedExtensions() {
        val tools = AgentLocalTools(
            context = RuntimeEnvironment.getApplication() as Context,
            logger = NoOpLogger,
            toolProfile = AgentToolProfile.ANDROID12_CORE,
            terminalToolsEnabled = { true },
            browserToolsEnabled = { true },
            deviceDirectToolsEnabled = { true },
            deviceSensitiveReadToolsEnabled = { true },
            deviceSensitiveActionToolsEnabled = { true },
            memoryToolsEnabled = { false },
            rootAvailable = { true },
            isToolEnabled = { true },
        )
        try {
            assertFalse(tools.isExtensionRuntimeInitialized)
            assertNull(tools.terminalExecutionContext)

            val contextResult = tools.execute(
                AgentModelClient.ToolCall("core-context", "get_current_context", "{}"),
            )
            assertTrue(contextResult.content.contains("datetime"))
            assertFalse(tools.isExtensionRuntimeInitialized)

            listOf(
                "app_functions" to "{}",
                "terminal" to "{}",
                "browser_use" to "{}",
                "tap" to "{}",
                "read_image" to """{"path":"/tmp/a.png"}""",
                "mind_read" to "{}",
            ).forEach { (name, args) ->
                val result = JSONObject(
                    tools.execute(AgentModelClient.ToolCall("c-$name", name, args)).content,
                )
                assertFalse(result.getBoolean("ok"))
                assertEquals("UNSUPPORTED_PLATFORM_FEATURE", result.getString("code"))
                assertFalse(tools.isExtensionRuntimeInitialized)
            }
        } finally {
            tools.close()
        }
        assertFalse(tools.isExtensionRuntimeInitialized)
    }

    @Test
    fun extendedProfileInitializesExtensionsOnDemand() {
        val tools = AgentLocalTools(
            context = RuntimeEnvironment.getApplication() as Context,
            logger = NoOpLogger,
            toolProfile = AgentToolProfile.HIGH_VERSION_EXTENDED,
            terminalToolsEnabled = { false },
            browserToolsEnabled = { false },
            memoryToolsEnabled = { false },
            rootAvailable = { false },
        )
        try {
            assertFalse(tools.isExtensionRuntimeInitialized)
            assertNotNull(tools.terminalExecutionContext)
            assertTrue(tools.isExtensionRuntimeInitialized)
        } finally {
            tools.close()
        }
    }

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
