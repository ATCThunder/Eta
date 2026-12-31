package io.github.mangi.eta.agent.skill

import android.content.Context
import android.content.res.AssetManager
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.SkillRegistryEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

private const val BUILTIN_SKILL_MANIFEST_ASSET = "builtin_skills/manifest.json"
internal const val BUILTIN_SKILL_SOURCE = "builtin"
internal const val USER_SKILL_SOURCE = "user"
private const val BUILTIN_SOURCE = BUILTIN_SKILL_SOURCE
private const val USER_SOURCE = USER_SKILL_SOURCE
private const val INSTALL_STATE_INSTALLED = "installed"
private const val INSTALL_STATE_REMOVED_BUILTIN = "removed_builtin"

internal fun isSafeBuiltinSkillInstallation(targetDir: File): Boolean {
    val skillFile = File(targetDir, "SKILL.md")
    return !isSymbolicLinkSafe(targetDir) &&
        !isSymbolicLinkSafe(skillFile) &&
        runCatching { skillFile.isFile }.getOrDefault(false)
}

/** 无法确认链接状态时按符号链接处理，避免把不安全路径继续当作普通目录读取。 */
internal fun isSymbolicLinkSafe(file: File): Boolean =
    runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(true)

/** 内置技能 manifest 条目。 */
private data class BuiltinSkillAsset(
    val id: String = "",
    val name: String = "",
    val description: String = "",
    val assetPath: String = "",
    val hasScripts: Boolean = false,
    val hasReferences: Boolean = false,
    val hasAssets: Boolean = false,
    val hasEvals: Boolean = false,
)

/** 注册表中的技能状态记录。 */
private data class SkillRegistryEntry(
    val enabled: Boolean = true,
    val source: String = USER_SOURCE,
    val installState: String = INSTALL_STATE_INSTALLED,
)

// =====================================================================================
// SkillRegistryStore — 持久化技能安装元数据；技能正文仍保留在文件树中。
// =====================================================================================

private class SkillRegistryStore(
    context: Context,
) {
    private val appContext = context.applicationContext

    fun read(): LinkedHashMap<String, SkillRegistryEntry> {
        return runCatching { readStrict() }.getOrElse { linkedMapOf() }
    }

    fun readStrict(): LinkedHashMap<String, SkillRegistryEntry> = runBlocking(Dispatchers.IO) {
        EtaDatabase.get(appContext)
            .skillDao()
            .registryEntries()
            .associateTo(linkedMapOf()) { entity ->
                entity.skillId to SkillRegistryEntry(
                    enabled = entity.enabled,
                    source = entity.source.ifBlank { USER_SOURCE },
                    installState = entity.installState.ifBlank { INSTALL_STATE_INSTALLED },
                )
            }
    }

    fun write(entries: Map<String, SkillRegistryEntry>) {
        runBlocking(Dispatchers.IO) {
            EtaDatabase.get(appContext)
                .skillDao()
                .replaceRegistry(
                    entries.toSortedMap().map { (skillId, value) ->
                        SkillRegistryEntity(
                            skillId = skillId,
                            enabled = value.enabled,
                            source = value.source,
                            installState = value.installState,
                        )
                    }
                )
        }
    }

    fun set(skillId: String, entry: SkillRegistryEntry) {
        runBlocking(Dispatchers.IO) {
            EtaDatabase.get(appContext)
                .skillDao()
                .upsertRegistryEntry(
                    SkillRegistryEntity(
                        skillId = skillId,
                        enabled = entry.enabled,
                        source = entry.source,
                        installState = entry.installState,
                    )
                )
        }
    }

    fun remove(skillId: String) {
        runBlocking(Dispatchers.IO) {
            EtaDatabase.get(appContext)
                .skillDao()
                .deleteRegistryEntry(skillId)
        }
    }
}

// =====================================================================================
// BuiltinSkillAssetStore — 从 assets 读取并安装内置技能
// =====================================================================================

private class BuiltinSkillAssetStore(
    private val context: Context,
    private val skillsRoot: File,
) {
    private val builtins: List<BuiltinSkillAsset> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        runCatching {
            context.assets.open(BUILTIN_SKILL_MANIFEST_ASSET).bufferedReader().use { reader ->
                val json = JSONObject(reader.readText())
                val arr = json.optJSONArray("skills") ?: return@runCatching emptyList()
                (0 until arr.length()).mapNotNull { i ->
                    val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                    BuiltinSkillAsset(
                        id = obj.optString("id"),
                        name = obj.optString("name"),
                        description = obj.optString("description"),
                        assetPath = obj.optString("assetPath"),
                        hasScripts = obj.optBoolean("hasScripts"),
                        hasReferences = obj.optBoolean("hasReferences"),
                        hasAssets = obj.optBoolean("hasAssets"),
                        hasEvals = obj.optBoolean("hasEvals"),
                    )
                }.filter { it.id.isNotBlank() && it.assetPath.isNotBlank() }
            }
        }.getOrElse { emptyList() }
    }

    fun listBuiltins(): List<BuiltinSkillAsset> = builtins

    fun findBuiltin(skillId: String): BuiltinSkillAsset? =
        listBuiltins().firstOrNull { it.id == skillId }

    fun seedMissingBuiltins(registryStore: SkillRegistryStore) {
        val registry = registryStore.read()
        val currentBuiltins = listBuiltins()
        val builtinIds = currentBuiltins.mapTo(mutableSetOf()) { it.id }
        var changed = false

        // 清理已从 manifest 下线的旧内置技能，不动用户自行安装的同名技能。
        val retiredIds = registry.entries
            .filter { (id, entry) -> entry.source == BUILTIN_SOURCE && id !in builtinIds }
            .map { it.key }
        retiredIds.forEach { retiredId ->
            val targetDir = File(skillsRoot, retiredId)
            if (Files.exists(targetDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                deleteSkillPathWithoutFollowingLinks(skillsRoot, targetDir)
            }
            registry.remove(retiredId)
            changed = true
        }

        currentBuiltins.forEach { builtin ->
            val entry = registry[builtin.id]
            if (entry?.installState == INSTALL_STATE_REMOVED_BUILTIN) return@forEach
            if (entry?.source == USER_SOURCE) return@forEach
            val targetDir = File(skillsRoot, builtin.id)
            val synced = runCatching {
                if (!isSafeBuiltinSkillInstallation(targetDir)) {
                    installBuiltinInternal(builtin)
                } else {
                    syncBuiltinSkillFileIfChanged(builtin, targetDir)
                }
            }.onFailure { error ->
                AndroidAgentLogger.warnThrottled("builtin_skill_sync:${builtin.id}") {
                    "Builtin skill sync skipped: id=${builtin.id}, type=${error.safeLogType()}"
                }
            }.isSuccess
            if (!synced) return@forEach
            if (entry?.source == BUILTIN_SOURCE && entry.installState == INSTALL_STATE_INSTALLED) {
                return@forEach
            }
            registry[builtin.id] = SkillRegistryEntry(
                enabled = true,
                source = BUILTIN_SOURCE,
                installState = INSTALL_STATE_INSTALLED,
            )
            changed = true
        }
        if (changed) registryStore.write(registry)
    }

    private fun syncBuiltinSkillFileIfChanged(builtin: BuiltinSkillAsset, targetDir: File) {
        val assetBytes = runCatching {
            context.assets.open("${builtin.assetPath}/SKILL.md").use { it.readBytes() }
        }.getOrNull() ?: return
        val localFile = File(targetDir, "SKILL.md")
        val localBytes = runCatching { localFile.readBytes() }.getOrNull()
        if (localBytes != null && localBytes.contentEquals(assetBytes)) return
        // 若 SKILL.md 曾被特权进程改写或置为只读导致当前 UID 无法直接覆写，先 unlink 旧 inode 再重建。
        val rewritten = runCatching {
            if (localBytes == null) {
                Files.deleteIfExists(localFile.toPath())
            }
            localFile.writeBytes(assetBytes)
        }.isSuccess
        if (!rewritten) {
            Files.deleteIfExists(localFile.toPath())
            localFile.writeBytes(assetBytes)
        }
    }

    fun installBuiltin(skillId: String, registryStore: SkillRegistryStore) {
        val builtin = findBuiltin(skillId)
            ?: throw IllegalArgumentException("未找到内置 skill：$skillId")
        installBuiltinInternal(builtin)
        registryStore.set(
            skillId,
            SkillRegistryEntry(enabled = true, source = BUILTIN_SOURCE, installState = INSTALL_STATE_INSTALLED),
        )
    }

    private fun installBuiltinInternal(builtin: BuiltinSkillAsset) {
        val targetDir = File(skillsRoot, builtin.id)
        if (Files.exists(targetDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            if (!deleteSkillPathWithoutFollowingLinks(skillsRoot, targetDir)) {
                error("无法安全清理内置 Skill 目录：${builtin.id}")
            }
        }
        copyAssetRecursively(context.assets, builtin.assetPath, targetDir)
    }

    private fun copyAssetRecursively(assetManager: AssetManager, assetPath: String, target: File) {
        val children = assetManager.list(assetPath).orEmpty()
        if (children.isEmpty()) {
            target.parentFile?.mkdirs()
            assetManager.open(assetPath).use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            return
        }
        if (!target.exists()) target.mkdirs()
        children.forEach { child ->
            copyAssetRecursively(assetManager, "$assetPath/$child", File(target, child))
        }
    }
}

// =====================================================================================
// SkillIndexService — 扫描、索引、管理技能
// =====================================================================================

class SkillIndexService(
    private val context: Context,
    private val skillsRoot: File,
) {
    private val indexLock = Any()
    private val registryStore = SkillRegistryStore(context.applicationContext)
    private val builtinStore = BuiltinSkillAssetStore(context.applicationContext, skillsRoot)

    @Volatile
    private var builtinsSeeded = false

    @Volatile
    private var cachedManagementEntries: List<SkillIndexEntry>? = null

    /**
     * 所有可读写索引的入口都先在同一把跨进程锁内完成待处理文件事务与 Room 快照恢复。
     * 仅能读取文件、不具备 registry 恢复能力的 Loader 会由锁实现保持 fail-closed。
     */
    internal fun <T> withMutationLock(block: () -> T): T = SkillMutationLock.withLock(
        skillsRoot = skillsRoot,
        recoveryHandler = ::restoreRecoveredRegistry,
        block = block,
    )

    fun seedBuiltinSkillsIfNeeded() {
        withMutationLock {
            if (builtinsSeeded) return@withMutationLock
            synchronized(indexLock) {
                seedBuiltinSkillsLocked()
            }
        }
    }

    fun listSkillsForManagement(forceRefresh: Boolean = false): List<SkillIndexEntry> =
        withMutationLock {
            synchronized(indexLock) {
                if (forceRefresh) builtinsSeeded = false
                seedBuiltinSkillsLocked()
                if (forceRefresh) cachedManagementEntries = null
                cachedManagementEntries ?: buildManagementEntries().also {
                    cachedManagementEntries = it
                }
            }
        }

    fun listInstalledSkills(): List<SkillIndexEntry> =
        listSkillsForManagement().filter { it.installed && it.enabled && it.readable }

    fun findInstalledSkill(identifier: String): SkillIndexEntry? {
        val normalized = SkillParser.normalizeSkillLookup(identifier)
        if (normalized.isBlank()) return null
        val entries = listSkillsForManagement().filter { it.installed && it.enabled && it.readable }
        return entries.firstOrNull { SkillParser.normalizeSkillLookup(it.id) == normalized }
            ?: entries.firstOrNull { SkillParser.normalizeSkillLookup(it.name) == normalized }
            ?: entries.firstOrNull { SkillParser.normalizeSkillLookup(it.skillFilePath) == normalized }
            ?: entries.firstOrNull { SkillParser.normalizeSkillLookup(it.rootPath) == normalized }
    }

    fun setSkillEnabled(skillId: String, enabled: Boolean): SkillEntryResult {
        return try {
            withMutationLock {
                synchronized(indexLock) {
                    val entry = listSkillsForManagement().firstOrNull { it.id == skillId && it.installed }
                        ?: return@synchronized SkillEntryResult.Failure(
                            SkillManagementErrorCode.NOT_FOUND,
                            "未找到已安装 skill：$skillId",
                        )
                    if (!entry.readable && enabled) {
                        return@synchronized SkillEntryResult.Failure(
                            SkillManagementErrorCode.NOT_READABLE,
                            "无法启用不可读或已损坏的 skill：$skillId",
                        )
                    }
                    registryStore.set(
                        entry.id,
                        SkillRegistryEntry(enabled = enabled, source = entry.source, installState = INSTALL_STATE_INSTALLED),
                    )
                    invalidateIndexLocked()
                    SkillEntryResult.Success(entry.copy(enabled = enabled))
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SkillRecoveryRequiredException) {
            AndroidAgentLogger.warnThrottled("skill_toggle_recovery_required") {
                "Skill toggle blocked by pending recovery: type=${failure.safeLogType()}"
            }
            SkillEntryResult.Failure(
                SkillManagementErrorCode.RECOVERY_REQUIRED,
                "Skill 存储存在待恢复的变更，请打开 Skills 管理页后重试",
            )
        } catch (failure: IOException) {
            AndroidAgentLogger.warnThrottled("skill_toggle_io_failed") {
                "Skill toggle failed: type=${failure.safeLogType()}"
            }
            SkillEntryResult.Failure(SkillManagementErrorCode.STORAGE_ERROR, "无法保存 Skill 开关状态")
        } catch (failure: Exception) {
            AndroidAgentLogger.warnThrottled("skill_toggle_failed") {
                "Skill toggle failed: type=${failure.safeLogType()}"
            }
            SkillEntryResult.Failure(SkillManagementErrorCode.STORAGE_ERROR, "无法更新 Skill 开关状态")
        }
    }

    fun deleteSkill(skillId: String): Boolean = deleteSkillResult(skillId) is SkillDeleteResult.Success

    fun deleteSkillResult(skillId: String): SkillDeleteResult {
        return try {
            withMutationLock {
                synchronized(indexLock) {
                    val entry = listSkillsForManagement().firstOrNull { it.id == skillId && it.installed }
                        ?: return@synchronized SkillDeleteResult.Failure(
                            SkillManagementErrorCode.NOT_FOUND,
                            "未找到已安装 skill：$skillId",
                        )
                    val targetDir = managedSkillDirectory(entry)
                        ?: return@synchronized SkillDeleteResult.Failure(
                            SkillManagementErrorCode.NOT_FOUND,
                            "Skill 目录不在应用私有存储内：$skillId",
                        )
                    val registrySnapshot = captureRegistryRecoverySnapshots(listOf(entry.id)).single()
                    val operation = runCatching {
                        createSkillRecoveryOperationDirectory(skillsRoot)
                    }.getOrElse {
                        return@synchronized SkillDeleteResult.Failure(
                            SkillManagementErrorCode.STORAGE_ERROR,
                            "无法创建 Skill 删除事务",
                        )
                    }
                    val workRoot = skillInstallerWorkRoot(skillsRoot)
                    val backupRoot = File(operation, "backup")
                    if (!backupRoot.mkdir()) {
                        deleteSkillPathWithoutFollowingLinks(workRoot, operation)
                        return@synchronized SkillDeleteResult.Failure(
                            SkillManagementErrorCode.STORAGE_ERROR,
                            "无法创建 Skill 删除备份",
                        )
                    }
                    val backupDir = File(backupRoot, entry.id)
                    var registryMutationStarted = false
                    try {
                        val journal = PendingSkillRecoveryJournal.begin(
                            skillsRoot = skillsRoot,
                            operationDirectory = operation,
                            records = listOf(
                                SkillRecoveryRecord(
                                    id = entry.id,
                                    originalTargetExisted = true,
                                    registrySnapshot = registrySnapshot,
                                )
                            ),
                        )
                        moveSkillDirectoryAtomically(targetDir, backupDir)
                        journal.markBackupCompleted(entry.id)
                        registryMutationStarted = true
                        if (entry.source == BUILTIN_SOURCE) {
                            registryStore.set(
                                entry.id,
                                SkillRegistryEntry(
                                    enabled = false,
                                    source = BUILTIN_SOURCE,
                                    installState = INSTALL_STATE_REMOVED_BUILTIN,
                                ),
                            )
                        } else {
                            registryStore.remove(entry.id)
                        }
                        invalidateIndexLocked()
                        journal.clear()
                        SkillDeleteResult.Success(entry.id)
                    } catch (error: Exception) {
                        val journalExists = Files.exists(
                            File(operation, JOURNAL_FILE_NAME).toPath(),
                            LinkOption.NOFOLLOW_LINKS,
                        )
                        val rollbackComplete = !journalExists || runCatching {
                            val recovered = recoverPendingSkillOperations(skillsRoot)
                            restoreRecoveredRegistry(recovered)
                            completeRecoveredSkillOperations(skillsRoot, recovered)
                        }.isSuccess
                        if (!rollbackComplete) {
                            throw SkillRecoveryRequiredException(
                                "Skill 删除失败，且文件或 registry 尚未完整恢复",
                                error,
                            )
                        }
                        invalidateIndexLocked()
                        if (registryMutationStarted) throw error
                        SkillDeleteResult.Failure(
                            SkillManagementErrorCode.STORAGE_ERROR,
                            "Skill 删除失败，原文件已保留",
                        )
                    } finally {
                        if (!Files.exists(
                                File(operation, JOURNAL_FILE_NAME).toPath(),
                                LinkOption.NOFOLLOW_LINKS,
                            )
                        ) {
                            // 成功删除时备份内可能含历史 symlink，必须只 unlink，不能递归跟随。
                            deleteSkillPathWithoutFollowingLinks(workRoot, operation)
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SkillRecoveryRequiredException) {
            AndroidAgentLogger.warnThrottled("skill_delete_recovery_required") {
                "Skill delete blocked by pending recovery: type=${failure.safeLogType()}"
            }
            SkillDeleteResult.Failure(
                SkillManagementErrorCode.RECOVERY_REQUIRED,
                "Skill 存储存在待恢复的变更，请打开 Skills 管理页后重试",
            )
        } catch (failure: IOException) {
            AndroidAgentLogger.warnThrottled("skill_delete_io_failed") {
                "Skill delete failed: type=${failure.safeLogType()}"
            }
            SkillDeleteResult.Failure(SkillManagementErrorCode.STORAGE_ERROR, "无法删除 Skill")
        } catch (failure: Exception) {
            AndroidAgentLogger.warnThrottled("skill_delete_failed") {
                "Skill delete failed: type=${failure.safeLogType()}"
            }
            SkillDeleteResult.Failure(SkillManagementErrorCode.STORAGE_ERROR, "无法删除 Skill")
        }
    }

    fun installBuiltinSkill(skillId: String): SkillEntryResult {
        return try {
            withMutationLock {
                synchronized(indexLock) {
                    if (builtinStore.findBuiltin(skillId) == null) {
                        return@synchronized SkillEntryResult.Failure(
                            SkillManagementErrorCode.NOT_FOUND,
                            "未找到内置 skill：$skillId",
                        )
                    }
                    builtinStore.installBuiltin(skillId, registryStore)
                    invalidateIndexLocked()
                    val installed = findInstalledSkill(skillId)
                        ?: return@synchronized SkillEntryResult.Failure(
                            SkillManagementErrorCode.STORAGE_ERROR,
                            "安装内置 skill 后索引失败：$skillId",
                        )
                    SkillEntryResult.Success(installed)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SkillRecoveryRequiredException) {
            AndroidAgentLogger.warnThrottled("skill_reinstall_recovery_required") {
                "Builtin skill reinstall blocked by pending recovery: type=${failure.safeLogType()}"
            }
            SkillEntryResult.Failure(
                SkillManagementErrorCode.RECOVERY_REQUIRED,
                "Skill 存储存在待恢复的变更，请打开 Skills 管理页后重试",
            )
        } catch (failure: IOException) {
            AndroidAgentLogger.warnThrottled("skill_reinstall_io_failed") {
                "Builtin skill reinstall failed: type=${failure.safeLogType()}"
            }
            SkillEntryResult.Failure(SkillManagementErrorCode.STORAGE_ERROR, "无法恢复内置 Skill")
        } catch (failure: Exception) {
            AndroidAgentLogger.warnThrottled("skill_reinstall_failed") {
                "Builtin skill reinstall failed: type=${failure.safeLogType()}"
            }
            SkillEntryResult.Failure(SkillManagementErrorCode.STORAGE_ERROR, "无法恢复内置 Skill")
        }
    }

    /** 文件提交成功后，以单次 Room 事务登记用户 Skill，并同步清除索引缓存。 */
    internal fun registerInstalledUserSkills(skillIds: List<String>) {
        withMutationLock {
            synchronized(indexLock) {
                require(skillIds.none { builtinStore.findBuiltin(it) != null }) {
                    "不能把内置 Skill 登记为用户 Skill"
                }
                val registry = registryStore.readStrict()
                skillIds.distinct().forEach { skillId ->
                    registry[skillId] = SkillRegistryEntry(
                        enabled = true,
                        source = USER_SOURCE,
                        installState = INSTALL_STATE_INSTALLED,
                    )
                }
                registryStore.write(registry)
                invalidateIndexLocked()
            }
        }
    }

    /** 在正式目录发生任何移动前，持久化事务涉及 id 的完整旧 registry 状态。 */
    internal fun captureRegistryRecoverySnapshots(
        skillIds: List<String>,
    ): List<SkillRegistryRecoverySnapshot> = synchronized(indexLock) {
        val registry = registryStore.readStrict()
        skillIds.distinct().map { skillId ->
            val entry = registry[skillId]
            if (entry == null) {
                SkillRegistryRecoverySnapshot(skillId = skillId, entryExisted = false)
            } else {
                SkillRegistryRecoverySnapshot(
                    skillId = skillId,
                    entryExisted = true,
                    enabled = entry.enabled,
                    source = entry.source,
                    installState = entry.installState,
                )
            }
        }
    }

    /** 文件恢复完成后，以单次 Room 事务还原全部旧快照；失败时调用方保留 journal。 */
    internal fun restoreRecoveredRegistry(recovered: List<RecoveredSkillOperation>) {
        if (recovered.isEmpty()) return
        synchronized(indexLock) {
            val registry = registryStore.readStrict()
            recovered.flatMap { it.records }.forEach { record ->
                val snapshot = record.registrySnapshot
                if (snapshot.entryExisted) {
                    registry[snapshot.skillId] = SkillRegistryEntry(
                        enabled = snapshot.enabled,
                        source = snapshot.source,
                        installState = snapshot.installState,
                    )
                } else {
                    registry.remove(snapshot.skillId)
                }
            }
            registryStore.write(registry)
            invalidateIndexLocked()
        }
    }

    internal fun isBuiltinSkillId(skillId: String): Boolean =
        synchronized(indexLock) { builtinStore.findBuiltin(skillId) != null }

    private fun seedBuiltinSkillsLocked() {
        if (builtinsSeeded) return
        if (!skillsRoot.exists() && !skillsRoot.mkdirs()) {
            error("无法创建 Skills 目录：${skillsRoot.absolutePath}")
        }
        builtinStore.seedMissingBuiltins(registryStore)
        builtinsSeeded = true
        invalidateIndexLocked()
    }

    private fun buildManagementEntries(): List<SkillIndexEntry> {
        val registry = registryStore.read()
        val builtinAssets = builtinStore.listBuiltins().associateBy { it.id }
        val installed = scanInstalledEntries(registry, builtinAssets)
        val installedIds = installed.mapTo(mutableSetOf()) { it.id }
        val removedBuiltins = builtinAssets.values
            .asSequence()
            .filter { it.id !in installedIds && registry[it.id]?.installState == INSTALL_STATE_REMOVED_BUILTIN }
            .map { buildBuiltinPlaceholder(it, registry[it.id]) }
            .toList()
        return (installed + removedBuiltins).sortedWith(
            compareByDescending<SkillIndexEntry> { it.installed }
                .thenBy { sourceRank(it.source) }
                .thenBy { it.name.lowercase() },
        )
    }

    private fun invalidateIndexLocked() {
        cachedManagementEntries = null
    }

    private fun scanInstalledEntries(
        registry: Map<String, SkillRegistryEntry>,
        builtinAssets: Map<String, BuiltinSkillAsset>,
    ): List<SkillIndexEntry> {
        if (!skillsRoot.exists()) return emptyList()
        val canonicalRoot = runCatching { skillsRoot.canonicalFile.toPath() }.getOrNull() ?: return emptyList()
        val discovered = skillsRoot.walkTopDown()
            .onEnter { dir ->
                dir.name != ".git" &&
                    !isSymbolicLinkSafe(dir) &&
                    runCatching { dir.canonicalFile.toPath().startsWith(canonicalRoot) }.getOrDefault(false)
            }
            .filter {
                it.isFile && it.name == "SKILL.md" && !isSymbolicLinkSafe(it)
            }
            .mapNotNull { skillFile ->
                val skillDir = skillFile.parentFile ?: return@mapNotNull null
                runCatching {
                    buildInstalledEntry(skillDir, registry, builtinAssets)
                }.getOrElse { error ->
                    AndroidAgentLogger.warnThrottled("skill_scan_failed:${skillDir.name}") {
                        "Skipped unreadable skill directory: type=${error.safeLogType()}"
                    }
                    buildUnreadableEntry(skillDir, registry, builtinAssets)
                }
            }
            .toMutableList()

        // 顶层子目录自身无读权限时 walkTopDown 无法进入其内部，保底暴露为不可读条目以便在管理页清理。
        skillsRoot.listFiles().orEmpty().forEach { child ->
            if (
                !isSymbolicLinkSafe(child) &&
                runCatching { Files.isDirectory(child.toPath(), LinkOption.NOFOLLOW_LINKS) }.getOrDefault(false) &&
                child.listFiles() == null
            ) {
                buildUnreadableEntry(child, registry, builtinAssets)?.let(discovered::add)
            }
        }
        return discovered.distinctBy { it.rootPath }
    }

    private fun buildInstalledEntry(
        skillDir: File,
        registry: Map<String, SkillRegistryEntry>,
        builtinAssets: Map<String, BuiltinSkillAsset>,
    ): SkillIndexEntry? {
        val canonicalRoot = skillsRoot.canonicalFile.toPath()
        val canonicalDir = skillDir.canonicalFile
        val canonicalPath = canonicalDir.toPath()
        if (!canonicalPath.startsWith(canonicalRoot) || canonicalPath == canonicalRoot) return null
        val skillFile = File(canonicalDir, "SKILL.md")
        if (isSymbolicLinkSafe(skillFile)) return null
        val parsed = SkillParser.parseSkillFile(skillFile)
        if (parsed == null) {
            val fallbackId = SkillParser.sanitizeSkillId(canonicalDir.name, null)
            AndroidAgentLogger.warnThrottled("skill_unreadable:$fallbackId") {
                "Skipped unreadable or corrupted SKILL.md: id=$fallbackId"
            }
            return buildUnreadableEntry(canonicalDir, registry, builtinAssets)
        }
        val frontmatter = parsed.frontmatter
        val id = SkillParser.sanitizeSkillId(canonicalDir.name, frontmatter["name"])
        val metadata = frontmatter["metadata"]?.let { SkillParser.parseIndentedBlock(it) } ?: emptyMap()
        val registryState = registry[id]
        val builtinAsset = builtinAssets[id]
        return SkillIndexEntry(
            id = id,
            name = frontmatter["name"]?.ifBlank { id } ?: id,
            description = frontmatter["description"]?.trim().orEmpty(),
            compatibility = frontmatter["compatibility"]?.trim(),
            metadata = metadata,
            rootPath = canonicalDir.absolutePath,
            skillFilePath = skillFile.absolutePath,
            hasScripts = File(canonicalDir, "scripts").isDirectory,
            hasReferences = File(canonicalDir, "references").isDirectory,
            hasAssets = File(canonicalDir, "assets").isDirectory,
            hasEvals = File(canonicalDir, "evals").isDirectory,
            enabled = registryState?.enabled ?: true,
            source = registryState?.source?.ifBlank { null }
                ?: if (builtinAsset != null) BUILTIN_SOURCE else USER_SOURCE,
            installed = true,
            readable = true,
        )
    }

    private fun buildUnreadableEntry(
        skillDir: File,
        registry: Map<String, SkillRegistryEntry>,
        builtinAssets: Map<String, BuiltinSkillAsset>,
    ): SkillIndexEntry? {
        if (isSymbolicLinkSafe(skillDir)) return null
        val canonicalRoot = runCatching { skillsRoot.canonicalFile.toPath() }.getOrNull() ?: return null
        val canonicalDir = runCatching { skillDir.canonicalFile }.getOrNull() ?: return null
        val canonicalPath = canonicalDir.toPath()
        if (!canonicalPath.startsWith(canonicalRoot) || canonicalPath == canonicalRoot) return null
        val id = SkillParser.sanitizeSkillId(canonicalDir.name, null)
        val registryState = registry[id]
        val builtinAsset = builtinAssets[id]
        return SkillIndexEntry(
            id = id,
            name = builtinAsset?.name?.ifBlank { id } ?: id,
            description = context.getString(R.string.skill_i18n_unreadable_or_corrupted),
            rootPath = canonicalDir.absolutePath,
            skillFilePath = File(canonicalDir, "SKILL.md").absolutePath,
            hasScripts = false,
            hasReferences = false,
            hasAssets = false,
            hasEvals = false,
            enabled = false,
            source = registryState?.source?.ifBlank { null }
                ?: if (builtinAsset != null) BUILTIN_SOURCE else USER_SOURCE,
            installed = true,
            readable = false,
        )
    }

    private fun buildBuiltinPlaceholder(
        builtin: BuiltinSkillAsset,
        registryState: SkillRegistryEntry?,
    ): SkillIndexEntry {
        val targetDir = File(skillsRoot, builtin.id)
        val skillFile = File(targetDir, "SKILL.md")
        return SkillIndexEntry(
            id = builtin.id,
            name = builtin.name.ifBlank { builtin.id },
            description = builtin.description,
            rootPath = targetDir.absolutePath,
            skillFilePath = skillFile.absolutePath,
            hasScripts = builtin.hasScripts,
            hasReferences = builtin.hasReferences,
            hasAssets = builtin.hasAssets,
            hasEvals = builtin.hasEvals,
            enabled = registryState?.enabled ?: false,
            source = BUILTIN_SOURCE,
            installed = false,
        )
    }

    private fun sourceRank(source: String): Int = when (source) {
        BUILTIN_SOURCE -> 0
        else -> 2
    }

    private fun managedSkillDirectory(entry: SkillIndexEntry): File? {
        val canonicalRoot = skillsRoot.canonicalFile.toPath()
        val requested = File(entry.rootPath)
        if (isSymbolicLinkSafe(requested)) return null
        val canonical = runCatching { requested.canonicalFile }.getOrNull() ?: return null
        val candidatePath = canonical.toPath()
        return canonical.takeIf {
            candidatePath.startsWith(canonicalRoot) && candidatePath != canonicalRoot && it.isDirectory
        }
    }
}

// =====================================================================================
// SkillLoader — 加载技能正文和附属资源
// =====================================================================================

class SkillLoader(private val skillsRoot: File) {
    private val canonicalSkillsRoot = skillsRoot.canonicalFile
    private val resourceReader = SkillResourceReader(skillsRoot)

    fun load(entry: SkillIndexEntry, triggerReason: String): ResolvedSkillContext? =
        SkillMutationLock.withLock(skillsRoot) {
            loadAfterRecovery(entry, triggerReason)
        }

    private fun loadAfterRecovery(
        entry: SkillIndexEntry,
        triggerReason: String,
    ): ResolvedSkillContext? {
        if (!entry.installed) return null
        return try {
            val requestedRoot = File(entry.rootPath)
            if (isSymbolicLinkSafe(requestedRoot)) return null
            val skillDir = runCatching { requestedRoot.canonicalFile }.getOrNull() ?: return null
            val rootPath = canonicalSkillsRoot.toPath()
            val skillPath = skillDir.toPath()
            if (!skillPath.startsWith(rootPath) || skillPath == rootPath) return null
            val skillFile = File(skillDir, "SKILL.md")
            if (isSymbolicLinkSafe(skillFile)) return null
            val parsed = SkillParser.parseSkillFile(skillFile) ?: return null
            val loadedReferences = when (val resources = resourceReader.listResources(entry, "references")) {
                is SkillResourceListResult.Success -> resources.resources.map { it.relativePath }
                is SkillResourceListResult.Failure -> emptyList()
            }
            ResolvedSkillContext(
                skillId = entry.id,
                frontmatter = parsed.frontmatter,
                metadata = entry.metadata,
                bodyMarkdown = parsed.body,
                loadedReferences = loadedReferences,
                scriptsDir = File(skillDir, "scripts").takeIf { it.isDirectory }?.absolutePath,
                assetsDir = File(skillDir, "assets").takeIf { it.isDirectory }?.absolutePath,
                triggerReason = triggerReason,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AndroidAgentLogger.warnThrottled("skill_load_failed") {
                "Skill load failed: type=${failure.safeLogType()}"
            }
            null
        }
    }
}

// =====================================================================================
// SkillCompatibilityChecker — 兼容性检查
// =====================================================================================

object SkillCompatibilityChecker {
    fun evaluate(entry: SkillIndexEntry): SkillCompatibilityResult {
        val raw = buildString {
            append(entry.compatibility.orEmpty())
            if (entry.metadata.isNotEmpty()) {
                append(' ')
                append(entry.metadata.values.joinToString(" "))
            }
            append(' ')
            append(entry.description)
        }.lowercase()
        return when {
            raw.contains("apple-") || raw.contains("homekit") || raw.contains("healthkit") ->
                SkillCompatibilityResult(available = false, reason = "不支持 Apple 专属运行时")
            raw.contains("ios") && !raw.contains("android") ->
                SkillCompatibilityResult(available = false, reason = "该 Skill 标注为 iOS 专属")
            else -> SkillCompatibilityResult(available = true)
        }
    }
}

// =====================================================================================
// SkillRuntime — 工厂入口
// =====================================================================================

object SkillRuntime {
    @Volatile
    private var sharedIndexService: SkillIndexService? = null

    fun skillsRoot(context: Context): File = File(context.filesDir, "skills")

    fun createIndexService(context: Context): SkillIndexService {
        sharedIndexService?.let { return it }
        return synchronized(this) {
            sharedIndexService ?: SkillIndexService(
                context = context.applicationContext,
                skillsRoot = skillsRoot(context),
            ).also { sharedIndexService = it }
        }
    }

    fun createLoader(context: Context): SkillLoader =
        SkillLoader(skillsRoot(context))

    fun createPackageInstaller(context: Context): SkillPackageInstaller =
        SkillPackageInstaller(
            skillsRoot = skillsRoot(context),
            indexService = createIndexService(context),
        )

    fun createResourceReader(context: Context): SkillResourceReader =
        SkillResourceReader(skillsRoot(context))
}
