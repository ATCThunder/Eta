package io.github.mangi.eta.ui

import android.os.Looper
import android.view.ViewGroup
import androidx.compose.ui.platform.ComposeView
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = EtaApp::class, sdk = [31, 32])
class Android12StartupTest {
    @Test
    fun launcherAttachesChatContentWithOnlyTheCoreRuntime() {
        // Robolectric 不会启动独立的运行进程，模拟此时尚未绑定到服务的冷启动。
        shadowOf(RuntimeEnvironment.getApplication()).declareComponentUnbindable(
            AgentRuntimeWire.serviceIntent().component,
        )
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val app = activity.application as EtaApp
            assertNotNull(app.container)
            assertFalse(app.platformCapabilities.supportsExtendedRuntime)

            // 设置从 DataStore 异步加载，等首个 Compose 内容真正挂到启动窗口。
            val content = activity.findViewById<ViewGroup>(android.R.id.content)
            val main = shadowOf(Looper.getMainLooper())
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (content.getChildAt(0) !is ComposeView && System.nanoTime() < deadline) {
                main.idleFor(16, TimeUnit.MILLISECONDS)
                Thread.sleep(5)
            }
            assertTrue(content.getChildAt(0) is ComposeView)
            main.idleFor(32, TimeUnit.MILLISECONDS)
            assertFalse(activity.isFinishing)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
