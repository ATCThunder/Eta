package io.github.mangi.eta.agent.skill

import androidx.compose.runtime.Immutable

/**
 * 技能索引条目——对应磁盘上一个 [SKILL.md] 文件的元信息。
 */
@Immutable
data class SkillIndexEntry(
    val id: String,
    val name: String,
    val description: String,
    val compatibility: String? = null,
    val metadata: Map<String, String> = emptyMap(),
    val rootPath: String,
    val skillFilePath: String,
    val hasScripts: Boolean,
    val hasReferences: Boolean,
    val hasAssets: Boolean,
    val hasEvals: Boolean,
    val enabled: Boolean = true,
    val source: String = "user",
    val installed: Boolean = true,
    val readable: Boolean = true,
)

/** Skill 管理操作（启停、删除、重装内置）的稳定错误码。 */
enum class SkillManagementErrorCode {
    NOT_FOUND,
    NOT_READABLE,
    RECOVERY_REQUIRED,
    STORAGE_ERROR,
}

sealed interface SkillEntryResult {
    data class Success(val entry: SkillIndexEntry) : SkillEntryResult
    data class Failure(
        val code: SkillManagementErrorCode,
        val message: String,
    ) : SkillEntryResult
}

sealed interface SkillDeleteResult {
    data class Success(val skillId: String) : SkillDeleteResult
    data class Failure(
        val code: SkillManagementErrorCode,
        val message: String,
    ) : SkillDeleteResult
}

/**
 * 已解析的技能上下文——包含 SKILL.md 正文和附属目录路径。
 */
@Immutable
data class ResolvedSkillContext(
    val skillId: String,
    val frontmatter: Map<String, String>,
    val metadata: Map<String, String> = emptyMap(),
    val bodyMarkdown: String,
    val loadedReferences: List<String> = emptyList(),
    val scriptsDir: String? = null,
    val assetsDir: String? = null,
    val triggerReason: String,
)

@Immutable
data class SkillCompatibilityResult(
    val available: Boolean,
    val reason: String? = null,
)

/**
 * 单次 Agent 运行中解析出的技能上下文集合。
 */
@Immutable
data class SkillContext(
    val installedSkills: List<SkillIndexEntry> = emptyList(),
) {
    companion object {
        val EMPTY = SkillContext()
    }
}

/** SKILL.md 文件解析结果。 */
internal data class ParsedSkillFile(
    val frontmatter: Map<String, String>,
    val body: String,
)
