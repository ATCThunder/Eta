package io.github.mangi.eta.agent.memory

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.roleplay.CharacterMemoryTools
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.repository.CharacterMemoryRepository
import java.io.File
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class CharacterMemoryToolsTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        AppStrings.init(context)
        File(context.filesDir, "roleplay").deleteRecursively()
    }

    @After
    fun tearDown() {
        File(context.filesDir, "roleplay").deleteRecursively()
    }

    @Test
    fun policyScopeAndInvalidArgumentsReturnStableToolErrors() {
        val disabled = CharacterMemoryTools(context, "char-disabled") { false }.execute(
            call(CharacterMemoryTools.WRITE, "{}"),
        )
        assertError(disabled, "MEMORY_DISABLED")

        val tools = CharacterMemoryTools(context, "char-invalid") { true }
        assertError(
            tools.execute(call(CharacterMemoryTools.WRITE, JSONObject().put("mode", "append").toString())),
            "INVALID_TOOL_ARGUMENTS",
        )
        assertError(
            tools.execute(
                call(
                    CharacterMemoryTools.WRITE,
                    JSONObject()
                        .put("mode", "bogus")
                        .put("revision", "a".repeat(64))
                        .toString(),
                ),
            ),
            "INVALID_MEMORY_MODE",
        )
        assertError(
            tools.execute(
                call(
                    CharacterMemoryTools.GET,
                    JSONObject().put("query", "x".repeat(501)).toString(),
                ),
            ),
            "MEMORY_QUERY_TOO_LONG",
        )
    }

    @Test
    fun writeRespectsLengthBudgetRevisionAndConflictWithoutPartialWrites() {
        val id = "char-round-trip"
        CharacterMemoryRepository.replaceAll(context, id, "# 核心记忆\n- 旧")
        val initial = CharacterMemoryRepository.snapshot(context, id)
        val tools = CharacterMemoryTools(context, id) { true }

        val tooLong = tools.execute(
            call(
                CharacterMemoryTools.WRITE,
                JSONObject()
                    .put("mode", "append")
                    .put("revision", initial.revision)
                    .put("content", "a".repeat(3_501))
                    .toString(),
            ),
        )
        assertError(tooLong, "MEMORY_CONTENT_TOO_LONG")
        assertEquals(initial, CharacterMemoryRepository.snapshot(context, id))

        val appended = JSONObject(
            tools.execute(
                call(
                    CharacterMemoryTools.WRITE,
                    JSONObject()
                        .put("mode", "append")
                        .put("revision", initial.revision)
                        .put("content", "- 新")
                        .toString(),
                ),
            ).content,
        )
        assertTrue(appended.getBoolean("ok"))
        val latestRevision = appended.getString("revision")

        val staleConflict = JSONObject(
            tools.execute(
                call(
                    CharacterMemoryTools.WRITE,
                    JSONObject()
                        .put("mode", "append")
                        .put("revision", initial.revision)
                        .put("content", "- 冲突写入")
                        .toString(),
                ),
            ).content,
        )
        assertFalse(staleConflict.getBoolean("ok"))
        assertEquals("MEMORY_CONFLICT", staleConflict.getString("code"))
        assertEquals(latestRevision, staleConflict.getString("revision"))
        assertEquals(
            "# 核心记忆\n- 旧\n- 新",
            CharacterMemoryRepository.snapshot(context, id).content,
        )
    }

    private fun call(name: String, argumentsJson: String) =
        AgentModelClient.ToolCall("call-1", name, argumentsJson)

    private fun assertError(result: AgentModelClient.ToolResult, expectedCode: String) {
        val json = JSONObject(result.content)
        assertFalse(json.getBoolean("ok"))
        assertEquals(expectedCode, json.getString("code"))
        assertTrue(json.optString("message").isNotBlank())
    }
}
