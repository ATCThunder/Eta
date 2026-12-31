package io.github.mangi.eta.ui.state

import android.content.Context
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.mind.MindVolume
import io.github.mangi.eta.data.repository.AgentMemoryMutation
import io.github.mangi.eta.data.repository.AgentMemoryRepository
import io.github.mangi.eta.data.repository.AgentMemoryWriteResult
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class AgentMemoryStoreStateTest {
    private lateinit var context: Context
    private val job = SupervisorJob()
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        AppStrings.init(context)
        SettingsDataStore.init(context)
        AgentMemoryRepository.init(context)
        scope = CoroutineScope(job + Dispatchers.Main.immediate)
        File(context.filesDir, "memory").deleteRecursively()
        File(context.filesDir, "mind").deleteRecursively()
        AgentMemoryRepository.replaceAll("")
    }

    @After
    fun tearDown() {
        scope.cancel()
        awaitCondition { job.isCompleted }
        runCatching { AgentMemoryRepository.replaceAll("") }
        File(context.filesDir, "memory").deleteRecursively()
        File(context.filesDir, "mind").deleteRecursively()
    }

    @Test
    fun readFailureExposesUnavailableReasonAndRetryRestoresSafeState() {
        val initial = "# 核心记忆\n- 初始偏好"
        AgentMemoryRepository.replaceAll(initial)
        val memoryFile = File(File(context.filesDir, "memory"), "MEMORY.md")
        assertTrue(memoryFile.delete())
        assertTrue(memoryFile.mkdirs())

        val store = AgentMemoryStore(context, scope)
        store.refreshMemory()
        awaitCondition {
            !store.memoryState.isLoading && store.memoryState.unavailableReason != null
        }
        assertTrue(store.memoryState.canRetry)
        assertEquals("MEMORY_READ_FAILED", store.memoryState.unavailableCode)
        assertNotNull(store.memoryState.notice)
        assertFalse(store.memoryState.isAvailable)
        assertFalse(store.memoryState.canSave)
        assertTrue(store.memoryState.volumes.isEmpty())

        assertTrue(memoryFile.delete())
        AgentMemoryRepository.replaceAll(initial)
        store.memoryState.callbacks.onRetry()
        awaitCondition {
            !store.memoryState.isLoading &&
                store.memoryState.unavailableReason == null &&
                store.memoryState.volumes[MindVolume.MEMORY]?.savedContent == initial
        }
        assertTrue(store.memoryState.isAvailable)
        assertFalse(store.memoryState.canRetry)
        assertNull(store.memoryState.notice)
        assertNull(store.memoryState.unavailableCode)
    }

    @Test
    fun conflictKeepsLocalDraftAndReloadLatestRefreshesSavedSnapshot() {
        val initial = "# 核心记忆\n- 初始"
        val initialSnapshot = AgentMemoryRepository.replaceAll(initial)
        val store = AgentMemoryStore(context, scope)
        store.refreshMemory()
        awaitCondition {
            !store.memoryState.isLoading && store.memoryState.volumes.containsKey(MindVolume.MEMORY)
        }
        store.selectVolume(MindVolume.MEMORY)
        assertEquals(initial, store.memoryState.savedContent)
        val localDraft = "# 核心记忆\n- 本地草稿"
        store.updateMemoryDraft(localDraft)

        val external = AgentMemoryRepository.mutate(
            AgentMemoryMutation.Append(initialSnapshot.revision, "- 外部修改"),
        ) as AgentMemoryWriteResult.Success
        assertEquals(
            initialSnapshot.revision,
            store.memoryState.volumes.getValue(MindVolume.MEMORY).savedRevision,
        )

        store.saveMemory()
        awaitCondition {
            !store.memoryState.isSaving &&
                store.memoryState.volumes[MindVolume.MEMORY]?.hasConflict == true
        }
        val conflicted = store.memoryState.volumes.getValue(MindVolume.MEMORY)
        assertEquals(localDraft, conflicted.draft)
        assertEquals(external.snapshot.content, conflicted.savedContent)
        assertEquals(external.snapshot.revision, conflicted.savedRevision)
        assertEquals(localDraft, store.memoryState.draft)
        assertEquals(external.snapshot.content, AgentMemoryRepository.snapshot().content)
        assertFalse(AgentMemoryRepository.snapshot().content.contains("本地草稿"))

        store.memoryState.callbacks.onReloadLatestAfterConflict(MindVolume.MEMORY)
        awaitCondition {
            store.memoryState.volumes[MindVolume.MEMORY]?.hasConflict == false &&
                store.memoryState.draft == external.snapshot.content
        }
        assertEquals(external.snapshot.content, store.memoryState.savedContent)
    }

    @Test
    fun saveFailureKeepsDraftAndRetryPersistsIt() {
        val initial = "# 核心记忆\n- 初始"
        AgentMemoryRepository.replaceAll(initial)
        val store = AgentMemoryStore(context, scope)
        store.refreshMemory()
        awaitCondition {
            !store.memoryState.isLoading && store.memoryState.volumes.containsKey(MindVolume.MEMORY)
        }
        store.selectVolume(MindVolume.MEMORY)
        val draft = "# 核心记忆\n- 保存失败后重试"
        store.updateMemoryDraft(draft)

        val memoryFile = File(File(context.filesDir, "memory"), "MEMORY.md")
        assertTrue(memoryFile.delete())
        assertTrue(memoryFile.mkdirs())
        store.saveMemory()
        awaitCondition { !store.memoryState.isSaving && store.memoryState.canRetry }
        assertNotNull(store.memoryState.notice)
        assertEquals(draft, store.memoryState.volumes.getValue(MindVolume.MEMORY).draft)
        assertEquals(initial, store.memoryState.volumes.getValue(MindVolume.MEMORY).savedContent)

        assertTrue(memoryFile.delete())
        AgentMemoryRepository.replaceAll(initial)
        store.memoryState.callbacks.onRetry()
        awaitCondition {
            !store.memoryState.isSaving && AgentMemoryRepository.snapshot().content == draft
        }
        assertFalse(store.memoryState.canRetry)
        assertNull(store.memoryState.notice)
        assertEquals(
            store.memoryState.volumes.getValue(MindVolume.MEMORY).savedRevision,
            AgentMemoryRepository.snapshot().revision,
        )
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition() && System.nanoTime() < deadline) {
            ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS)
            Thread.sleep(1)
        }
        assertTrue("condition was not satisfied before timeout", condition())
    }
}
