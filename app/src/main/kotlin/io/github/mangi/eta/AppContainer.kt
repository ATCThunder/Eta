package io.github.mangi.eta

import android.content.Context
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.mind.MindPulseCoordinator
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.agent.terminal.TerminalRuntime
import io.github.mangi.eta.agent.voice.asr.SpeechOssUpload
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.platform.ExtendedFeatureProfile
import io.github.mangi.eta.core.platform.PlatformCapabilities
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.repository.AgentMemoryRepository
import io.github.mangi.eta.data.repository.AppearanceSettingsRepository
import io.github.mangi.eta.data.repository.LinuxEnvironmentSettingsRepository
import io.github.mangi.eta.data.repository.McpServerRepository
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import io.github.mangi.eta.ui.app.PredictiveBackController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * 主进程显式依赖与运行时装配容器。
 *
 * 集中声明主进程存储、仓库、设备运行时的初始化顺序及后台预热任务，
 * 避免 `:voice` / `:recognition` 等辅助进程误触发主进程重型依赖，
 * 并作为后续逐步将全局单例仓库演进为构造器注入的统一入口。
 */
internal class AppContainer(
    private val appContext: Context,
    val platformCapabilities: PlatformCapabilities = PlatformCapabilities(),
) {
    val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val appearanceSettingsRepository: AppearanceSettingsRepository = AppearanceSettingsRepository
    val agentMemoryRepository: AgentMemoryRepository = AgentMemoryRepository
    val providerRepository: ProviderRepository = ProviderRepository
    val mcpServerRepository: McpServerRepository = McpServerRepository
    val scheduledTaskRepository: ScheduledTaskRepository = ScheduledTaskRepository
    val linuxEnvironmentSettingsRepository: LinuxEnvironmentSettingsRepository = LinuxEnvironmentSettingsRepository

    /**
     * 按依赖顺序完成核心同步装配；未迁移的扩展能力仅在扩展运行档可用时装配，
     * 且每项单独隔离失败，保证 Android 12 核心聊天、Skills、悬浮助手与记忆不被扩展阻塞。
     */
    fun initialize() {
        val extendedProfile = platformCapabilities.extendedProfile

        // 高版本扩展装配保留原有顺序；低版本不加载、不探测、不注册。
        if (extendedProfile.terminal) {
            runExtendedInitialization("terminal") { TerminalRuntime.initialize(appContext) }
        }
        if (extendedProfile.root) {
            runExtendedInitialization("root") { RootAccess.initialize(appContext) }
        }

        SettingsDataStore.init(appContext)

        val predictiveBackEnabled = runCatching {
            runBlocking(Dispatchers.IO) {
                appearanceSettingsRepository.settings().predictiveBackEnabled
            }
        }.getOrElse { throwable ->
            if (throwable is CancellationException) throw throwable
            AndroidAgentLogger.warn("Appearance settings load failed: type=${throwable.safeLogType()}")
            true
        }
        if (platformCapabilities.supportsPredictiveBack) {
            PredictiveBackController.apply(appContext.applicationInfo, predictiveBackEnabled)
        }

        agentMemoryRepository.init(appContext)
        providerRepository.init(appContext)
        // 仓库 init 只记录 applicationContext，开销可忽略；跳过它会让未迁移页面在 API 31 导航时崩溃。
        // 真正有平台风险的是 MCP 前台服务、闹钟重排与终端/语音预热，它们仍按扩展运行档门禁。
        runExtendedInitialization("mcp") { mcpServerRepository.init(appContext) }
        runExtendedInitialization("scheduled_tasks") { scheduledTaskRepository.init(appContext) }

        scheduleBackgroundWarmup(extendedProfile)
    }

    private fun runExtendedInitialization(step: String, block: () -> Unit) {
        runCatching(block).onFailure { throwable ->
            if (throwable is CancellationException) throw throwable
            AndroidAgentLogger.warn(
                "Extended initialization skipped: step=$step, type=${throwable.safeLogType()}",
            )
        }
    }

    private fun scheduleBackgroundWarmup(extendedProfile: ExtendedFeatureProfile) {
        if (extendedProfile.root && extendedProfile.terminal) {
            applicationScope.launch {
                runCatching {
                    // 先等 Root 探测结果：启动时与探测抢跑会把无法确认的 root 任务当作运行中。
                    RootAccess.awaitOrRetryIfPreviouslyGranted(appContext)
                    TerminalRuntime.backgroundJobs(appContext).resume()
                }.onFailure { throwable ->
                    if (throwable is CancellationException) throw throwable
                    AndroidAgentLogger.warn(
                        "Terminal background warmup failed: type=${throwable.safeLogType()}",
                    )
                }
            }
        }
        if (extendedProfile.scheduledTasks) {
            applicationScope.launch {
                runCatching {
                    scheduledTaskRepository.reconcileAfterRestartOrClockChange(
                        recomputeAllSchedules = false,
                        rescheduleAlarm = true,
                        context = appContext,
                    )
                }.onFailure { throwable ->
                    if (throwable is CancellationException) throw throwable
                    AndroidAgentLogger.warn(
                        "Scheduled task reconcile failed: type=${throwable.safeLogType()}",
                    )
                }
            }
        }
        if (extendedProfile.speech) {
            applicationScope.launch {
                runCatching {
                    SpeechOssUpload(appContext).retryPending(appContext)
                }.onFailure { throwable ->
                    if (throwable is CancellationException) throw throwable
                    AndroidAgentLogger.warn(
                        "Eta speech cleanup unavailable: type=${throwable.safeLogType()}",
                    )
                }
            }
        }
        if (extendedProfile.mindPulse) {
            applicationScope.launch {
                runCatching {
                    MindPulseCoordinator.initialize(appContext)
                }.onFailure { throwable ->
                    if (throwable is CancellationException) throw throwable
                    AndroidAgentLogger.warn(
                        "Agent mind pulse warmup failed: type=${throwable.safeLogType()}",
                    )
                }
            }
        }
        if (extendedProfile.linuxEnvironment || extendedProfile.skillsPrewarm) {
            applicationScope.launch {
                if (extendedProfile.linuxEnvironment) {
                    runCatching {
                        linuxEnvironmentSettingsRepository.initialize(appContext)
                    }.onFailure { throwable ->
                        if (throwable is CancellationException) throw throwable
                        AndroidAgentLogger.warn(
                            "Linux environment warmup failed: type=${throwable.safeLogType()}",
                        )
                    }
                }
                if (extendedProfile.skillsPrewarm) {
                    runCatching {
                        SkillRuntime.createIndexService(appContext).listInstalledSkills()
                    }.onFailure { throwable ->
                        if (throwable is CancellationException) throw throwable
                        AndroidAgentLogger.warn(
                            "Agent skill index prewarm failed: type=${throwable.safeLogType()}",
                        )
                    }
                }
            }
        }
    }
}
