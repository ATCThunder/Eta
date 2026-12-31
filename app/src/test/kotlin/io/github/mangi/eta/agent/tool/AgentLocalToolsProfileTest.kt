package io.github.mangi.eta.agent.tool

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import io.github.mangi.eta.agent.device.RootShellDeviceController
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
import org.robolectric.Shadows.shadowOf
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
                "launch_app" to """{"display":"virtual"}""",
                "get_clipboard" to "{}",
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
    @Config(sdk = [31], application = android.app.Application::class)
    @Suppress("DEPRECATION")
    fun coreSearchAndLaunchStayOnTheMainDisplayWithoutProbingPrivilegedBackends() {
        val app = RuntimeEnvironment.getApplication()
        val pkg = "example.checkin"
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = ResolveInfo().apply {
            nonLocalizedLabel = "签到示例"
            activityInfo = ActivityInfo().apply {
                packageName = pkg
                name = "$pkg.MainActivity"
                exported = true
                applicationInfo = ApplicationInfo().apply { packageName = pkg }
            }
        }
        val pm = shadowOf(app.packageManager)
        pm.addResolveInfoForIntent(launcher, resolved)
        pm.addResolveInfoForIntent(Intent(launcher).setPackage(pkg), resolved)
        AgentLocalTools(
            context = app,
            logger = NoOpLogger,
            toolProfile = AgentToolProfile.ANDROID12_CORE,
            rootAvailable = { error("unexpected root probe") },
            virtualDisplayEnabled = { error("unexpected virtual display probe") },
            lsposedAvailable = { error("unexpected LSPosed probe") },
            isToolEnabled = { true },
        ).use { tools ->
            fun runTool(name: String, args: String) =
                JSONObject(tools.execute(AgentModelClient.ToolCall("test-$name", name, args)).content)
            val apps = runTool("search_apps", """{"query":"签到示例"}""").getJSONArray("apps")
            assertEquals(pkg, apps.getJSONObject(0).getString("package_name"))
            val launched = runTool("launch_app", """{"package_name":"$pkg"}""")
            assertEquals("main", launched.getString("canvas"))
            assertEquals(0, launched.getInt("display_id"))
            assertEquals("unconfirmed", launched.getString("launch_status"))
            assertEquals(pkg, shadowOf(app).nextStartedActivity?.component?.packageName)
            assertFalse(tools.isExtensionRuntimeInitialized)
        }
    }

    @Test
    @Config(sdk = [31, 33], application = android.app.Application::class)
    fun coreObservesOnDemandWithoutRootOrExtensionsAndHonorsServiceLoss() {
        var vision = true
        var connected = true
        val requests = mutableListOf<Boolean>()
        val screen = AgentModelClient.ModelImage("test-screen", "image/png", 12, 2, 3, "screen")
        val tools = AgentLocalTools(
            context = RuntimeEnvironment.getApplication() as Context,
            logger = NoOpLogger,
            toolProfile = AgentToolProfile.ANDROID12_CORE,
            supportsImageInput = { vision },
            rootAvailable = { error("core must not probe root") },
            isToolEnabled = { true },
            beforeToolExecution = {
                if (connected) ToolExecutionDecision.Allow
                else ToolExecutionDecision.Reject("ACCESSIBILITY_UNAVAILABLE", "disconnected")
            },
            screenObservationProvider = { options ->
                check(options.includeUiTree)
                requests += options.includeScreenshot
                RootShellDeviceController.Observation(
                    content = """{"ok":true}""",
                    image = screen.takeIf { options.includeScreenshot },
                    elementObservation = null,
                    coordinateSpace = null,
                )
            },
        )
        fun execute(name: String, args: String = "{}") =
            tools.execute(AgentModelClient.ToolCall("test-$name", name, args))
        try {
            val withImage = """{"include_screenshot":true}"""
            assertTrue(execute("observe_screen").images.isEmpty())
            assertEquals(listOf(screen), execute("observe_screen", withImage).images)
            vision = false
            val rejected = execute("observe_screen", withImage)
            assertTrue(rejected.images.isEmpty())
            assertEquals("IMAGE_INPUT_UNSUPPORTED", JSONObject(rejected.content).getString("code"))
            assertTrue(execute("observe_screen").images.isEmpty())
            assertEquals("ROOT_REQUIRED", JSONObject(execute("press_key", """{"button":"PASTE"}""").content).getString("code"))
            val longAppend = JSONObject().put("mode", "append").put("text", "字".repeat(1_200))
            val noFocus = JSONObject(execute("type_text", longAppend.toString()).content)
            assertEquals("ACCESSIBILITY_UNAVAILABLE", noFocus.getString("code"))
            assertFalse(noFocus.getString("message").contains("剪贴板"))
            longAppend.put("text", "字".repeat(4_001))
            assertEquals("TEXT_TOO_LONG", JSONObject(execute("type_text", longAppend.toString()).content).getString("code"))
            connected = false
            for (name in listOf("observe_screen", "tap")) {
                assertEquals("ACCESSIBILITY_UNAVAILABLE", JSONObject(execute(name).content).getString("code"))
            }
            assertEquals(listOf(false, true, false), requests)
            assertFalse(tools.isExtensionRuntimeInitialized)
        } finally {
            tools.close()
        }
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
