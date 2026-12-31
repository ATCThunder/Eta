package io.github.mangi.eta.agent.accessibility

import android.app.Application
import android.graphics.Rect
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import io.github.mangi.eta.agent.device.RootShellDeviceController
import io.github.mangi.eta.agent.device.ScrollDirection
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.GuiControlCoordinator
import io.github.mangi.eta.agent.tool.AgentLocalTools
import io.github.mangi.eta.agent.tool.AgentToolProfile
import io.github.mangi.eta.core.AgentLogger
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AccessibilityPlatformCompatibilityTest {
    @Test
    @Config(sdk = [31, 32, 33])
    @Suppress("DEPRECATION")
    fun legacyScrollActionsWorkWithoutAndroid14DirectionalAction() {
        val node = AccessibilityNodeInfo.obtain()
        try {
            assertFalse(with(AccessibilityScrollHeuristics) { node.hasScrollCapability() })
            assertNull(AccessibilityScrollHeuristics.chooseScrollMethod(node, ScrollDirection.DOWN))
            // 旧式 forward 只有在节点已有纵向滚动证据时才可当作向下滚动。
            node.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP)
            node.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            assertTrue(with(AccessibilityScrollHeuristics) { node.hasScrollCapability() })
            assertEquals(
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
                AccessibilityScrollHeuristics.chooseScrollMethod(node, ScrollDirection.DOWN)?.actionId,
            )
        } finally {
            node.recycle()
        }
    }

    @Test
    fun android14StillUsesDirectionalScrollWhenItIsTheOnlyAction() {
        val node = AccessibilityNodeInfo().apply {
            addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_IN_DIRECTION)
        }
        val method = AccessibilityScrollHeuristics.chooseScrollMethod(node, ScrollDirection.DOWN)
        assertEquals(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_IN_DIRECTION.id, method?.actionId)
        assertEquals(android.view.View.FOCUS_DOWN, method?.args?.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_DIRECTION_INT))
    }

    @Test
    @Config(sdk = [31, 33])
    fun unsupportedProtectionBackendDoesNotAttemptAndroid14Broadcast() {
        var status: AccessibilityProtectionClient.ControlStatus? = null
        AccessibilityProtectionClient.setEnabled(RuntimeEnvironment.getApplication(), true) { status = it.status }
        assertEquals(AccessibilityProtectionClient.ControlStatus.UNAVAILABLE, status)
    }

    @Test
    @Config(sdk = [31, 32, 33])
    @Suppress("DEPRECATION")
    fun mainDisplayCheckInRemainsClickableWhenScreenshotIsExcluded() {
        withConnectedService { service ->
            val clicks = AtomicInteger()
            showCheckInWindow(service, "今日签到") { clicks.incrementAndGet() }
            val reads = AtomicInteger()
            val device = RootShellDeviceController(
                NoOpLogger,
                rootAvailable = { false },
                screenshotExcludedPackages = {
                    reads.incrementAndGet()
                    setOf("entry.app")
                },
            )
            val executor = Executors.newSingleThreadExecutor()
            fun observe(screenshot: Boolean) = executor.submit<RootShellDeviceController.Observation> {
                device.observe(
                    includeScreenshot = screenshot,
                    includeUiTree = true,
                    maxNodes = 60,
                    allowAutoScreenshotFallback = true,
                )
            }.get(5, TimeUnit.SECONDS)
            try {
                val tree = observe(false)
                assertEquals("今日签到", JSONObject(tree.content).getJSONArray("ui_nodes").getJSONObject(0).getString("text"))
                assertFalse(JSONObject(tree.content).getJSONObject("screenshot").getBoolean("requested"))
                assertNull(tree.image)
                assertEquals(0, reads.get())
                val blocked = observe(true)
                assertEquals(1, reads.get())
                assertNotNull(blocked.elementObservation)
                assertNull(blocked.image)
                assertNull(blocked.coordinateSpace)
                val result = JSONObject(blocked.content).getJSONObject("screenshot")
                assertTrue(result.getBoolean("critical_window_missing"))
                assertFalse(result.getBoolean("attached"))

                val elements = requireNotNull(blocked.elementObservation)
                val snapshot = requireNotNull(elements.accessibilitySnapshot)
                val click = executor.submit<AgentAccessibilityService.NodeActionResult> {
                    service.clickNode(snapshot, elements.nodes.single().index)
                }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
                while (!click.isDone && System.nanoTime() < deadline) {
                    shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(1)
                }
                val action = click.get(1, TimeUnit.SECONDS)
                assertTrue(action.code, action.ok)
                assertEquals("ACTION_CLICK", action.method)
                assertEquals(1, clicks.get())
            } finally {
                executor.shutdownNow()
                device.close()
            }
        }
    }

    @Test
    @Config(sdk = [31, 32, 33])
    fun displayCaptureSubmitsOnceAndNeverFallsThroughToPerWindowCapture() {
        withConnectedService { service ->
            val executor = Executors.newSingleThreadExecutor()
            val submissions = AtomicInteger()
            try {
                val capture = executor.submit<AgentAccessibilityService.ScreenshotCaptureResult> {
                    service.captureScreenshotExcludingOverlays {
                        submissions.incrementAndGet()
                    }
                }.get(5, TimeUnit.SECONDS)
                assertEquals(1, submissions.get())
                assertEquals(1, capture.expectedWindows)
                assertEquals(capture.bitmap != null, capture.complete)
                capture.bitmap?.recycle()
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun observationKeepsNodesWhenNoWindowCanBeCaptured() {
        withConnectedService { service ->
            val root = AccessibilityNodeInfo().apply {
                packageName = "example.app"
                className = "android.widget.Button"
                text = "继续"
                isVisibleToUser = true
                isEnabled = true
                isClickable = true
                setBoundsInScreen(Rect(10, 10, 100, 80))
                addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN)
            }
            val window = AccessibilityWindowInfo.obtain().also {
                shadowOf(it).setType(AccessibilityWindowInfo.TYPE_APPLICATION)
                shadowOf(it).setRoot(root)
            }
            shadowOf(service).setWindowsOnDisplay(0, listOf(window))
            val executor = Executors.newSingleThreadExecutor()
            val observation = try {
                executor.submit<RootShellDeviceController.Observation> {
                    RootShellDeviceController(NoOpLogger, rootAvailable = { false })
                        .observe(includeScreenshot = true, includeUiTree = true, maxNodes = 60)
                }.get(3, TimeUnit.SECONDS)
            } finally {
                executor.shutdownNow()
            }
            val json = JSONObject(observation.content)
            assertTrue(json.getBoolean("ok"))
            assertEquals("继续", json.getJSONArray("ui_nodes").getJSONObject(0).getString("text"))
            assertNotNull(observation.elementObservation)
            assertNull(observation.image)
            assertNull(observation.coordinateSpace)
            val screenshot = json.getJSONObject("screenshot")
            assertFalse(screenshot.getBoolean("attached"))
            assertEquals("failed", screenshot.getString("quality"))
            assertEquals("SCREENSHOT_UNAVAILABLE", screenshot.getString("code"))
            assertTrue(service.globalActionResult("HOME").ok)
        }
    }

    @Test
    fun emptyWindowCaptureReleasesSubmissionCallback() {
        withConnectedService { service ->
            val submissions = AtomicInteger()
            val executor = Executors.newSingleThreadExecutor()
            try {
                val capture = executor.submit<AgentAccessibilityService.ScreenshotCaptureResult> {
                    service.captureScreenshotExcludingOverlays(setOf("entry.app")) {
                        submissions.incrementAndGet()
                    }
                }.get(2, TimeUnit.SECONDS)
                assertEquals(1, submissions.get())
                assertNull(capture.bitmap)
                assertFalse(capture.complete)
                assertFalse(capture.timedOut)
                assertEquals(0, capture.expectedWindows)
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun protectionUsesStoredState() {
        val context = RuntimeEnvironment.getApplication()
        Settings.Global.putInt(context.contentResolver, AccessibilityProtectionProtocol.SETTING_NAME, 1)
        assertTrue(AccessibilityProtectionClient.isEnabled(context))
        Settings.Global.putInt(context.contentResolver, AccessibilityProtectionProtocol.SETTING_NAME, 0)
        assertFalse(AccessibilityProtectionClient.isEnabled(context))
    }

    @Test
    @Config(sdk = [31, 32, 33])
    fun checkInToolsReadConfirmationRejectStaleTapAndReleaseControl() {
        withConnectedService { service ->
            val clicks = AtomicInteger()
            showCheckInWindow(service, "今日签到") {
                clicks.incrementAndGet()
                showCheckInWindow(service, "今日已签到")
            }
            val coordinator = GuiControlCoordinator()
            val executor = Executors.newSingleThreadExecutor()
            try {
                AgentLocalTools(
                    context = service.applicationContext,
                    logger = NoOpLogger,
                    guiControl = coordinator.openRun("check-in", AgentRunController()),
                    toolProfile = AgentToolProfile.ANDROID12_CORE,
                    rootAvailable = { error("unexpected root probe") },
                    isToolEnabled = { true },
                    screenshotExcludedPackages = { error("a readable button needs no screenshot") },
                ).use { tools ->
                    fun execute(name: String, args: JSONObject = JSONObject()): JSONObject {
                        val call = AgentModelClient.ToolCall("test-$name", name, args.toString())
                        val pending = executor.submit<AgentModelClient.ToolResult> { tools.execute(call) }
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (!pending.isDone && System.nanoTime() < deadline) {
                            // 让主线程处理节点操作，同时推进动作后等待界面稳定使用的虚拟时钟。
                            shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.MILLISECONDS)
                            Thread.sleep(2)
                        }
                        val result = pending.get(1, TimeUnit.SECONDS)
                        assertTrue(result.images.isEmpty())
                        return JSONObject(result.content)
                    }

                    val before = execute("observe_screen")
                    assertEquals("check-in", coordinator.state.value.ownerRunId)
                    val button = before.getJSONArray("ui_nodes").getJSONObject(0)
                    assertEquals("今日签到", button.getString("text"))
                    val target = JSONObject()
                        .put("observation_id", before.getString("observation_id"))
                        .put("index", button.getInt("index"))
                    val tap = execute("tap_element", target)
                    assertTrue(tap.optString("code"), tap.getBoolean("ok"))
                    assertEquals("ACTION_CLICK", tap.getString("method"))
                    val after = tap.getJSONObject("after")
                    assertTrue(after.getBoolean("screen_changed"))
                    assertEquals("今日已签到", after.getJSONArray("ui_nodes").getJSONObject(0).getString("text"))
                    assertEquals("STALE_OBSERVATION", execute("tap_element", target).getString("code"))
                    assertEquals(1, clicks.get())
                    assertTrue(execute("release_gui").getBoolean("ok"))
                    assertNull(coordinator.state.value.ownerRunId)
                    assertFalse(tools.isExtensionRuntimeInitialized)
                }
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun showCheckInWindow(service: AgentAccessibilityService, label: String, onClick: (() -> Unit)? = null) {
        val root = AccessibilityNodeInfo.obtain().apply {
            packageName = "example.checkin"
            className = "android.widget.Button"
            text = label
            isVisibleToUser = true
            isEnabled = true
            isClickable = onClick != null
            setBoundsInScreen(Rect(10, 10, 100, 80))
        }
        shadowOf(root).setOnPerformActionListener { action, _ ->
            if (action == AccessibilityNodeInfo.ACTION_CLICK && onClick != null) {
                onClick()
                true
            } else false
        }
        val window = AccessibilityWindowInfo.obtain().also {
            shadowOf(it).setType(AccessibilityWindowInfo.TYPE_APPLICATION)
            shadowOf(it).setRoot(root)
        }
        shadowOf(service).setWindowsOnDisplay(0, listOf(window))
    }

    private inline fun withConnectedService(block: (AgentAccessibilityService) -> Unit) {
        val controller = Robolectric.buildService(AgentAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            block(service)
        } finally {
            controller.destroy()
        }
    }

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
