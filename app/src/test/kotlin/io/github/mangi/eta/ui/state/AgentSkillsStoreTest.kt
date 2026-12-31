package io.github.mangi.eta.ui.state

import android.content.Context
import io.github.mangi.eta.agent.skill.JOURNAL_FILE_NAME
import io.github.mangi.eta.agent.skill.SkillIndexService
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.agent.skill.skillInstallerWorkRoot
import io.github.mangi.eta.data.db.EtaDatabase
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "zh-rCN")
class AgentSkillsStoreTest {
    private lateinit var context: Context
    private lateinit var skillsRoot: File
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.Main.immediate)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
        skillsRoot = SkillRuntime.skillsRoot(context)
        cleanSkillsStorage()
    }

    @After
    fun tearDown() {
        scope.cancel()
        awaitCondition { job.isCompleted }
        cleanSkillsStorage()
        EtaDatabase.closeForTests()
    }

    @Test
    fun refreshListsInstalledSkillAndIsolatesCorruptEntry() {
        writeSkill("store-demo", "Store demo skill.")
        writeRawSkill("broken-skill", byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00))
        val store = AgentSkillsStore(context, scope)

        store.refreshSkills()

        awaitCondition {
            !store.skillsState.isLoading &&
                store.skillsState.skills.any { it.id == "store-demo" }
        }
        val healthy = store.skillsState.skills.single { it.id == "store-demo" }
        assertTrue(healthy.readable)
        assertTrue(healthy.enabled)
        val broken = store.skillsState.skills.single { it.id == "broken-skill" }
        assertFalse(broken.readable)
        assertFalse(broken.enabled)
        assertEquals(null, store.skillsState.notice)
    }

    @Test
    fun toggleSkillPersistsAcrossStoreInstancesAndUnreadableSkillIsIgnored() {
        writeSkill("toggle-demo", "Toggle persistence skill.")
        writeRawSkill("broken-skill", byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00))
        val store = AgentSkillsStore(context, scope)
        store.refreshSkills()
        awaitCondition {
            !store.skillsState.isLoading &&
                store.skillsState.skills.any { it.id == "toggle-demo" }
        }

        store.toggleSkill("toggle-demo", false)

        awaitCondition {
            store.skillsState.skills.firstOrNull { it.id == "toggle-demo" }?.enabled == false
        }
        val persistedDisabled = SkillIndexService(context, skillsRoot)
            .listSkillsForManagement(forceRefresh = true)
            .single { it.id == "toggle-demo" }
        assertFalse(persistedDisabled.enabled)

        store.toggleSkill("broken-skill", true)
        assertFalse(
            store.skillsState.skills.single { it.id == "broken-skill" }.enabled,
        )

        val secondStore = AgentSkillsStore(context, scope)
        secondStore.refreshSkills()
        awaitCondition {
            !secondStore.skillsState.isLoading &&
                secondStore.skillsState.skills.any { it.id == "toggle-demo" }
        }
        assertFalse(
            secondStore.skillsState.skills.single { it.id == "toggle-demo" }.enabled,
        )

        secondStore.toggleSkill("toggle-demo", true)
        awaitCondition {
            secondStore.skillsState.skills.firstOrNull { it.id == "toggle-demo" }?.enabled == true
        }
        assertTrue(
            SkillIndexService(context, skillsRoot)
                .listSkillsForManagement(forceRefresh = true)
                .single { it.id == "toggle-demo" }
                .enabled,
        )
    }

    @Test
    fun deleteCorruptUserSkillRemovesEntryAndKeepsStoreUsable() {
        writeRawSkill("broken-skill", byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00))
        val store = AgentSkillsStore(context, scope)
        store.refreshSkills()
        awaitCondition {
            !store.skillsState.isLoading &&
                store.skillsState.skills.any { it.id == "broken-skill" }
        }

        store.deleteSkill("broken-skill")

        awaitCondition { store.skillsState.skills.none { it.id == "broken-skill" } }
        assertFalse(File(skillsRoot, "broken-skill").exists())
        assertFalse(store.skillsState.notice?.isError == true)
    }

    @Test
    fun toggleFailureRevertsOptimisticStateAndShowsErrorNotice() {
        writeSkill("healthy-demo", "Healthy skill.")
        val store = AgentSkillsStore(context, scope)
        store.refreshSkills()
        awaitCondition {
            !store.skillsState.isLoading &&
                store.skillsState.skills.any { it.id == "healthy-demo" }
        }
        val workRoot = skillInstallerWorkRoot(skillsRoot)
            .also { assertTrue(it.mkdirs() || it.isDirectory) }
        val operation = File(workRoot, "operation-${UUID.randomUUID()}")
            .also { assertTrue(it.mkdir()) }
        File(operation, JOURNAL_FILE_NAME).writeText("{not-json")

        store.toggleSkill("healthy-demo", false)

        awaitCondition { store.skillsState.notice?.isError == true }
        assertTrue(
            store.skillsState.skills.single { it.id == "healthy-demo" }.enabled,
        )
    }

    @Test
    fun pendingRecoveryFailureShowsStableNoticeWithoutCrashingList() {
        writeSkill("healthy-demo", "Healthy skill.")
        val workRoot = skillInstallerWorkRoot(skillsRoot)
            .also { assertTrue(it.mkdirs() || it.isDirectory) }
        val operation = File(
            workRoot,
            "operation-${UUID.randomUUID()}",
        ).also { assertTrue(it.mkdir()) }
        File(operation, JOURNAL_FILE_NAME).writeText("{not-json")
        val store = AgentSkillsStore(context, scope)

        store.refreshSkills()

        awaitCondition { !store.skillsState.isLoading }
        assertNotNull(store.skillsState.notice)
        assertTrue(store.skillsState.notice?.isError == true)
        assertTrue(store.skillsState.skills.isEmpty())
    }

    private fun writeSkill(id: String, description: String) {
        writeRawSkill(
            id,
            """
            ---
            name: $id
            description: $description
            ---

            # $id
            """.trimIndent().encodeToByteArray(),
        )
    }

    private fun writeRawSkill(id: String, content: ByteArray) {
        val directory = File(skillsRoot, id).also { it.mkdirs() }
        File(directory, "SKILL.md").writeBytes(content)
    }

    private fun cleanSkillsStorage() {
        skillsRoot.deleteRecursively()
        File(context.filesDir, ".eta-skill-installer").deleteRecursively()
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition() && System.nanoTime() < deadline) {
            ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS)
            Thread.sleep(1)
        }
        assertTrue("条件未在限定时间内满足", condition())
    }
}
