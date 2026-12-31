package io.github.mangi.eta.agent.skill

import io.github.mangi.eta.agent.tool.AgentSkillTools
import io.github.mangi.eta.data.db.EtaDatabase
import java.io.File
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentSkillToolsTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Before
    fun setUp() {
        EtaDatabase.closeForTests()
        RuntimeEnvironment.getApplication().deleteDatabase("eta.db")
    }

    @Test
    fun enabledSkillIsListedReadAndInvokedFromAppPrivateDirectory() {
        val fixture = fixture()
        try {
            val list = fixture.execute { tools -> tools.list(JSONObject()) }
            assertTrue(list.toString(), list.getBoolean("ok"))
            assertEquals(1, list.getInt("count"))
            assertEquals("alpha", list.getJSONArray("items").getJSONObject(0).getString("id"))

            val read = fixture.execute { tools ->
                tools.read(JSONObject().put("skillId", "alpha"))
            }
            assertTrue(read.toString(), read.getBoolean("ok"))
            assertTrue(read.getString("bodyMarkdown").contains("Alpha body"))

            val resource = fixture.execute { tools ->
                tools.readResource(
                    JSONObject()
                        .put("skillId", "alpha")
                        .put("relativePath", "references/guide.md"),
                )
            }
            assertTrue(resource.toString(), resource.getBoolean("ok"))
            assertEquals("alpha guide", resource.getString("text"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun corruptSkillIsIsolatedFromListAndInvocation() {
        val fixture = fixture(withCorruptSkill = true)
        try {
            val list = fixture.execute { tools -> tools.list(JSONObject()) }
            assertTrue(list.getBoolean("ok"))
            assertEquals(1, list.getInt("count"))

            val readCorrupt = fixture.execute { tools ->
                tools.read(JSONObject().put("skillId", "broken"))
            }
            assertFalse(readCorrupt.getBoolean("ok"))
            assertEquals("NOT_FOUND", readCorrupt.getString("code"))

            val includeDisabled = fixture.execute { tools ->
                tools.list(JSONObject().put("query", "broken"))
            }
            assertTrue(includeDisabled.getBoolean("ok"))
            assertEquals(0, includeDisabled.getInt("count"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun resourcePathValidationReturnsStableCodes() {
        val fixture = fixture()
        try {
            val traversal = fixture.execute { tools ->
                tools.readResource(
                    JSONObject()
                        .put("skillId", "alpha")
                        .put("relativePath", "../outside.txt"),
                )
            }
            assertFalse(traversal.getBoolean("ok"))
            assertEquals("INVALID_RELATIVE_PATH", traversal.getString("code"))

            val missingSkill = fixture.execute { tools ->
                tools.readResource(JSONObject().put("relativePath", "references/guide.md"))
            }
            assertFalse(missingSkill.getBoolean("ok"))
            assertEquals("MISSING_PARAM", missingSkill.getString("code"))

            val missingPath = fixture.execute { tools ->
                tools.readResource(JSONObject().put("skillId", "alpha"))
            }
            assertFalse(missingPath.getBoolean("ok"))
            assertEquals("MISSING_PARAM", missingPath.getString("code"))

            val missingPaths = fixture.execute { tools ->
                tools.installFromGitHub(JSONObject().put("repository", "owner/repo"))
            }
            assertFalse(missingPaths.getBoolean("ok"))
            assertEquals("MISSING_PARAM", missingPaths.getString("code"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun pendingRecoveryReturnsStableToolErrorsInsteadOfThrowing() {
        val fixture = fixture()
        try {
            val workRoot = skillInstallerWorkRoot(fixture.skillsRoot)
                .also { assertTrue(it.mkdirs() || it.isDirectory) }
            val operation = File(
                workRoot,
                "operation-${UUID.randomUUID()}",
            ).also { assertTrue(it.mkdir()) }
            File(operation, JOURNAL_FILE_NAME).writeText("{not-json")

            val list = fixture.execute { tools -> tools.list(JSONObject()) }
            assertFalse(list.getBoolean("ok"))
            assertEquals("SKILL_RECOVERY_REQUIRED", list.getString("code"))

            val read = fixture.execute { tools ->
                tools.read(JSONObject().put("skillId", "alpha"))
            }
            assertFalse(read.getBoolean("ok"))
            assertEquals("SKILL_RECOVERY_REQUIRED", read.getString("code"))

            val resource = fixture.execute { tools ->
                tools.readResource(
                    JSONObject()
                        .put("skillId", "alpha")
                        .put("relativePath", "references/guide.md"),
                )
            }
            assertFalse(resource.getBoolean("ok"))
            assertEquals("SKILL_RECOVERY_REQUIRED", resource.getString("code"))
        } finally {
            fixture.close()
        }
    }

    private fun fixture(withCorruptSkill: Boolean = false): Fixture {
        val context = RuntimeEnvironment.getApplication()
        val skillsRoot = temporaryFolder.newFolder("skills")
        val alphaRoot = File(skillsRoot, "alpha").also { it.mkdirs() }
        File(alphaRoot, "SKILL.md").writeText(
            """
            ---
            name: alpha
            description: Alpha skill fixture.
            ---

            # Alpha body
            """.trimIndent()
        )
        File(alphaRoot, "references/guide.md").apply {
            parentFile?.mkdirs()
            writeText("alpha guide")
        }
        if (withCorruptSkill) {
            val brokenRoot = File(skillsRoot, "broken").also { it.mkdirs() }
            File(brokenRoot, "SKILL.md").writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00))
        }
        val service = SkillIndexService(context, skillsRoot)
        service.listSkillsForManagement(forceRefresh = true)
        val tools = AgentSkillTools(
            skillIndexService = service,
            skillLoader = SkillLoader(skillsRoot),
            skillResourceReader = SkillResourceReader(skillsRoot),
            githubSkillSource = null,
            skillPackageInstaller = null,
            runAvailableSkillIds = setOf("alpha"),
            pendingSkillConflict = null,
            isClosed = { false },
        )
        return Fixture(skillsRoot, tools)
    }

    private fun Fixture.execute(block: (AgentSkillTools) -> String): JSONObject =
        JSONObject(block(tools))

    private data class Fixture(
        val skillsRoot: File,
        val tools: AgentSkillTools,
    ) {
        fun close() {
            tools.close()
        }
    }
}
