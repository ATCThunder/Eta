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
    fun android12CoreProfileExposesMainDisplayToolsAlongsideContextSkillsAndMemory() {
        val tools = fullCatalog(AgentToolProfile.ANDROID12_CORE)
        val names = tools.names()

        assertEquals(
            setOf(
                "get_current_context",
                "search_apps", "launch_app", "observe_screen", "release_gui",
                "tap", "tap_area", "tap_element", "long_press", "long_press_element",
                "swipe", "scroll", "scroll_element", "type_text", "press_key",
                "wait", "wait_for_text", "wait_for_package",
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
            "web_search", "fetch_url", "get_clipboard", "set_clipboard", "open_system_panel",
            "present_to_user", "open_uri", "mind_read", "mind_update",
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
        assertTrue("observe_screen" in projected)
        assertFalse("present_to_user" in projected)
        assertEquals(
            "UNSUPPORTED_PLATFORM_FEATURE",
            coreCapabilities.unavailableCode("terminal"),
        )
    }

    @Test
    fun coreProjectionPreventsRootAndVirtualActionsWithoutMutatingTheExtendedCatalog() {
        val full = fullCatalog(AgentToolProfile.HIGH_VERSION_EXTENDED)
        val caps = AgentToolCapabilities(rootAvailable = true, toolProfile = AgentToolProfile.ANDROID12_CORE)
        val core = caps.project(full)
        assertFalse(core.properties("launch_app").has("display"))
        assertTrue(full.properties("launch_app").has("display"))
        assertFalse(core.properties("press_key").getJSONObject("button").getJSONArray("enum").toString().contains("PASTE"))
        assertTrue(full.properties("press_key").getJSONObject("button").getJSONArray("enum").toString().contains("PASTE"))
    }

    @Test
    fun disconnectedServiceHidesObservationsAndGesturesButAllowsRelease() {
        val caps = AgentToolCapabilities(
            rootAvailable = false,
            accessibilityAvailable = false,
            toolProfile = AgentToolProfile.ANDROID12_CORE,
        )
        val names = AgentToolCatalog.build(terminalTools = false, browserTools = false, capabilities = caps).names()
        assertTrue(names.containsAll(listOf("search_apps", "launch_app", "release_gui")))
        for (name in listOf("observe_screen", "tap", "swipe", "type_text", "press_key", "wait_for_text")) {
            assertFalse(name in names)
            assertEquals("ACCESSIBILITY_UNAVAILABLE", caps.unavailableCode(name))
        }
    }

    private fun JSONArray.properties(name: String) =
        (0 until length()).map { getJSONObject(it).getJSONObject("function") }
            .single { it.getString("name") == name }
            .getJSONObject("parameters").getJSONObject("properties")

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
