package io.github.mangi.eta.agent.memory

import android.content.Context
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.repository.AgentMemoryAvailability
import io.github.mangi.eta.data.repository.AgentMemoryException
import io.github.mangi.eta.data.repository.AgentMemoryMutation
import io.github.mangi.eta.data.repository.AgentMemoryRepository
import io.github.mangi.eta.data.repository.AgentMemoryStore
import io.github.mangi.eta.data.repository.AgentMemoryWriteResult
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class AgentMemoryRoundTripTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        AppStrings.init(context)
        SettingsDataStore.init(context)
        AgentMemoryRepository.init(context)
        File(context.filesDir, "memory").deleteRecursively()
        AgentMemoryRepository.replaceAll("")
    }

    @After
    fun tearDown() {
        runCatching { AgentMemoryRepository.replaceAll("") }
        File(context.filesDir, "memory").deleteRecursively()
    }

    @Test
    fun readEditAndReopenRoundTripSurvivesRestart() {
        val initial = AgentMemoryRepository.replaceAll("# 核心记忆\n- 偏好简洁")
        assertEquals(initial, AgentMemoryRepository.snapshot())

        val read = AgentMemoryRepository.read(query = "偏好", maxChars = 200)
        assertEquals(1, read.matchedLines)
        assertTrue(read.content.contains("- 偏好简洁"))

        val appended = AgentMemoryRepository.mutate(
            AgentMemoryMutation.Append(
                revision = initial.revision,
                content = "## 项目\n- Eta",
            ),
        ) as AgentMemoryWriteResult.Success
        val replaced = AgentMemoryRepository.mutate(
            AgentMemoryMutation.ReplaceRange(
                revision = appended.snapshot.revision,
                startLine = 3,
                endLine = 4,
                content = "## 项目\n- Android 12",
            ),
        ) as AgentMemoryWriteResult.Success
        assertEquals("# 核心记忆\n- 偏好简洁\n## 项目\n- Android 12", replaced.snapshot.content)

        // 模拟进程重启：重新从 app 私有目录打开同一个 MEMORY.md。
        val reopened = AgentMemoryStore(context.filesDir)
        assertEquals(replaced.snapshot, reopened.snapshot())
        assertEquals(AgentMemoryAvailability.Available, reopened.availability())
    }

    @Test
    fun staleRevisionReturnsConflictWithoutOverwritingLatestContent() {
        val initial = AgentMemoryRepository.replaceAll("# 核心记忆\n- 原内容")
        val latest = AgentMemoryRepository.mutate(
            AgentMemoryMutation.Append(initial.revision, "- 新内容"),
        ) as AgentMemoryWriteResult.Success

        val conflict = AgentMemoryRepository.mutate(
            AgentMemoryMutation.ReplaceRange(
                revision = initial.revision,
                startLine = 1,
                endLine = 1,
                content = "# 过期覆盖",
            ),
        ) as AgentMemoryWriteResult.Conflict

        assertEquals(latest.snapshot, conflict.snapshot)
        assertEquals(latest.snapshot, AgentMemoryRepository.snapshot())
    }

    @Test
    fun lengthBudgetsAndUnavailableStateUseStableCodes() {
        val store = AgentMemoryStore(context.filesDir)
        val initial = store.replaceAll("# 核心记忆")

        val queryError = assertThrows(AgentMemoryException::class.java) {
            store.read(query = "x".repeat(AgentMemoryStore.MAX_QUERY_CHARS + 1))
        }
        assertEquals("MEMORY_QUERY_TOO_LONG", queryError.code)

        val contentError = assertThrows(AgentMemoryException::class.java) {
            store.mutate(
                AgentMemoryMutation.Append(
                    initial.revision,
                    "a".repeat(AgentMemoryStore.MAX_WRITE_CONTENT_CHARS + 1),
                ),
            )
        }
        assertEquals("MEMORY_CONTENT_TOO_LONG", contentError.code)
        assertEquals(initial, store.snapshot())

        val rangeError = assertThrows(AgentMemoryException::class.java) {
            store.mutate(AgentMemoryMutation.ReplaceRange(initial.revision, 2, 2, "越界"))
        }
        assertEquals("MEMORY_RANGE_INVALID", rangeError.code)
        assertEquals(initial, store.snapshot())

        val memoryFile = File(File(context.filesDir, "memory"), "MEMORY.md")
        val savedContent = memoryFile.readText()
        assertTrue(memoryFile.delete())
        assertTrue(memoryFile.mkdirs())
        val unavailable = AgentMemoryRepository.availability()
        assertTrue(unavailable is AgentMemoryAvailability.Unavailable)
        assertEquals("MEMORY_READ_FAILED", (unavailable as AgentMemoryAvailability.Unavailable).code)
        assertTrue(unavailable.message.isNotBlank())
        val readError = assertThrows(AgentMemoryException::class.java) {
            AgentMemoryRepository.read(query = "核心")
        }
        assertEquals("MEMORY_READ_FAILED", readError.code)

        assertTrue(memoryFile.delete())
        memoryFile.writeText(savedContent)
        assertEquals(AgentMemoryAvailability.Available, AgentMemoryRepository.availability())
    }
}
