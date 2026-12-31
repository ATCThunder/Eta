package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolProfileTest {
    @Test
    fun sdkBoundarySelectsCoreProfileForAndroid12Through13() {
        assertEquals(AgentToolProfile.ANDROID12_CORE, AgentToolProfile.forSdk(31))
        assertEquals(AgentToolProfile.ANDROID12_CORE, AgentToolProfile.forSdk(32))
        assertEquals(AgentToolProfile.ANDROID12_CORE, AgentToolProfile.forSdk(33))
        assertEquals(AgentToolProfile.HIGH_VERSION_EXTENDED, AgentToolProfile.forSdk(34))
        assertEquals(AgentToolProfile.HIGH_VERSION_EXTENDED, AgentToolProfile.forSdk(36))
    }

    @Test
    fun android12CoreProfileExposesOnlyContextSkillsAndMemoryTools() {
        val tools = fullCatalog(AgentToolProfile.ANDROID12_CORE)
        val names = tools.names()

        assertEquals(
            setOf(
                "get_current_context",
                "skills_list",
                "skills_read",
                "skills_read_resource",
                "skills_list_curated",
                "skills_inspect_github",
                "skills_install_from_github",
                "memory_get",
                "memory_write",
            ),
            names,
        )
        listOf(
            "app_functions", "terminal", "terminal_job", "read_file", "browser_use",
            "web_search", "fetch_url", "observe_screen", "release_gui", "launch_app",
            "present_to_user", "open_uri", "tap", "mind_read", "mind_update",
            "generate_image",
        ).forEach { name ->
            assertFalse("$name must be absent from core profile", name in names)
        }
    }

    @Test
    fun highVersionExtendedProfileKeepsExistingExtensions() {
        val names = fullCatalog(AgentToolProfile.HIGH_VERSION_EXTENDED).names()

        listOf(
            "app_functions", "terminal", "terminal_job", "terminal_daemon", "read_file",
            "browser_use", "web_search", "fetch_url", "observe_screen", "release_gui",
            "launch_app", "tap", "mind_read", "mind_update", "memory_get", "memory_write",
            "skills_list", "skills_read",
        ).forEach { name ->
            assertTrue("$name must remain available in extended profile", name in names)
        }
    }

    @Test
    fun coreCapabilitiesProjectionDropsExtensionToolsEvenFromFullCatalog() {
        val coreCapabilities = AgentToolCapabilities(
            rootAvailable = true,
            lsposedAvailable = true,
            toolProfile = AgentToolProfile.ANDROID12_CORE,
        )
        val full = fullCatalog(AgentToolProfile.HIGH_VERSION_EXTENDED)
        val projected = coreCapabilities.project(full).names()

        assertTrue("get_current_context" in projected)
        assertTrue("memory_get" in projected)
        assertFalse("terminal" in projected)
        assertFalse("app_functions" in projected)
        assertFalse("browser_use" in projected)
        assertFalse("observe_screen" in projected)
        assertEquals(
            "UNSUPPORTED_PLATFORM_FEATURE",
            coreCapabilities.unavailableCode("terminal"),
        )
    }

    private fun fullCatalog(profile: AgentToolProfile): JSONArray = AgentToolCatalog.build(
        terminalTools = true,
        browserTools = true,
        deviceDirectTools = true,
        deviceSensitiveReadTools = true,
        deviceSensitiveActionTools = true,
        skillGitHubDiscovery = true,
        skillGitHubInstall = true,
        memoryTools = true,
        memoryWritable = true,
        capabilities = AgentToolCapabilities(
            rootAvailable = true,
            lsposedAvailable = true,
            toolProfile = profile,
        ),
        toolProfile = profile,
    )

    private fun JSONArray.names(): Set<String> =
        (0 until length()).map { getJSONObject(it).getJSONObject("function").getString("name") }.toSet()
}
