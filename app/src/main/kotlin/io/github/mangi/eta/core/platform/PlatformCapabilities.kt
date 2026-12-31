package io.github.mangi.eta.core.platform

import android.os.Build

/** 应用当前依赖的 Android API 级别常量，供能力判断与测试共用。 */
internal object PlatformApiLevel {
    const val ANDROID_12 = 31
    const val ANDROID_13 = 33
    const val ANDROID_14 = 34
    const val ANDROID_16 = 36
    const val ANDROID_17 = 37
}

/** 平台能力不可用时返回的稳定原因；UI 根据枚举映射资源文案，不解析原始异常。 */
internal enum class UnsupportedReason(val errorCode: String) {
    PLATFORM_VERSION_TOO_LOW("UNSUPPORTED_PLATFORM_FEATURE"),
    FEATURE_NOT_ENABLED("FEATURE_NOT_ENABLED"),
}

/**
 * 需要平台版本门槛的功能标识。
 *
 * [requiredApiLevel] 是唯一门槛来源，能力查询与 UI 提示均从这里读取，避免散落 SDK 比较。
 */
internal enum class UnsupportedFeature(val requiredApiLevel: Int) {
    CORE_CHAT(PlatformApiLevel.ANDROID_12),
    SKILLS_CORE(PlatformApiLevel.ANDROID_12),
    TEXT_OVERLAY_ASSISTANT(PlatformApiLevel.ANDROID_12),
    MEMORY_CORE(PlatformApiLevel.ANDROID_12),
    APP_LOCALES(PlatformApiLevel.ANDROID_13),
    ASSISTANT_WAVE(PlatformApiLevel.ANDROID_13),
    ACCESSIBILITY_NODE_UNIQUE_ID(PlatformApiLevel.ANDROID_13),
    ACCESSIBILITY_DIRECTIONAL_SCROLL(PlatformApiLevel.ANDROID_14),
    ACCESSIBILITY_WINDOW_SCREENSHOT(PlatformApiLevel.ANDROID_14),
    NOTIFICATION_RUNTIME_PERMISSION(PlatformApiLevel.ANDROID_13),
    PREDICTIVE_BACK(PlatformApiLevel.ANDROID_13),
    SPECIAL_USE_FOREGROUND_SERVICE(PlatformApiLevel.ANDROID_14),
    APP_FUNCTIONS(PlatformApiLevel.ANDROID_16),
    LIVE_UPDATES(PlatformApiLevel.ANDROID_16),
    LOCAL_NETWORK_PERMISSION(PlatformApiLevel.ANDROID_17),
    EXTENDED_RUNTIME(PlatformApiLevel.ANDROID_14),
}

/** 单个能力在当前离线平台上的可用性结果。 */
internal data class FeatureAvailability(
    val feature: UnsupportedFeature,
    val supported: Boolean,
    val requiredApiLevel: Int,
    val currentSdkInt: Int,
    val reason: UnsupportedReason?,
) {
    val errorCode: String? get() = reason?.errorCode
}

/** Android 12 核心运行档：聊天、Skills、悬浮助手文本链路与本地记忆。 */
internal data class CoreFeatureProfile(
    val chat: Boolean,
    val skills: Boolean,
    val textOverlayAssistant: Boolean,
    val memory: Boolean,
) {
    val available: Boolean
        get() = chat && skills && textOverlayAssistant && memory
}

/** 尚未完成 Android 12 迁移的扩展能力运行档；沿用原 Android 14+ 行为。 */
internal data class ExtendedFeatureProfile(
    val scheduledTasks: Boolean,
    val mcpServer: Boolean,
    val terminal: Boolean,
    val root: Boolean,
    val speech: Boolean,
    val mindPulse: Boolean,
    val linuxEnvironment: Boolean,
    val skillsPrewarm: Boolean,
    val browser: Boolean,
    val guiVirtualDisplay: Boolean,
    val xposedIntegration: Boolean,
) {
    val available: Boolean
        get() = scheduledTasks &&
            mcpServer &&
            terminal &&
            root &&
            speech &&
            mindPulse &&
            linuxEnvironment &&
            skillsPrewarm &&
            browser &&
            guiVirtualDisplay &&
            xposedIntegration
}

/**
 * 集中式平台能力合同。
 *
 * 所有 Android 版本判断从 [PlatformCapabilities] 读取；默认使用真实 [Build.VERSION.SDK_INT]，
 * 测试通过构造参数注入任意 SDK 值。合同本身不依赖 Compose，也不在签名中暴露高版本平台类型。
 */
internal class PlatformCapabilities(
    private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
) {
    val sdkInt: Int get() = sdkIntProvider()

    /** Android 12 核心档（API 31+）：聊天、Skills、文本悬浮助手与本地记忆。 */
    val supportsAndroid12Core: Boolean get() = sdkInt >= PlatformApiLevel.ANDROID_12
    @get:androidx.annotation.ChecksSdkIntAtLeast(api = PlatformApiLevel.ANDROID_13)
    val supportsAppLocales: Boolean get() = sdkInt >= UnsupportedFeature.APP_LOCALES.requiredApiLevel
    @get:androidx.annotation.ChecksSdkIntAtLeast(api = PlatformApiLevel.ANDROID_13)
    val supportsAssistantWave: Boolean get() = sdkInt >= UnsupportedFeature.ASSISTANT_WAVE.requiredApiLevel
    @get:androidx.annotation.ChecksSdkIntAtLeast(api = PlatformApiLevel.ANDROID_13)
    val supportsAccessibilityNodeUniqueId: Boolean get() = sdkInt >= UnsupportedFeature.ACCESSIBILITY_NODE_UNIQUE_ID.requiredApiLevel
    @get:androidx.annotation.ChecksSdkIntAtLeast(api = PlatformApiLevel.ANDROID_14)
    val supportsDirectionalScroll: Boolean get() = sdkInt >= UnsupportedFeature.ACCESSIBILITY_DIRECTIONAL_SCROLL.requiredApiLevel
    @get:androidx.annotation.ChecksSdkIntAtLeast(api = PlatformApiLevel.ANDROID_14)
    val supportsAccessibilityWindowScreenshot: Boolean get() = sdkInt >= UnsupportedFeature.ACCESSIBILITY_WINDOW_SCREENSHOT.requiredApiLevel
    val supportsNotificationRuntimePermission: Boolean get() = sdkInt >= PlatformApiLevel.ANDROID_13
    val supportsPredictiveBack: Boolean get() = sdkInt >= PlatformApiLevel.ANDROID_13
    val supportsSpecialUseForegroundService: Boolean get() = sdkInt >= PlatformApiLevel.ANDROID_14
    val supportsAppFunctions: Boolean get() = sdkInt >= PlatformApiLevel.ANDROID_16
    val supportsLiveUpdates: Boolean get() = sdkInt >= PlatformApiLevel.ANDROID_16
    val supportsLocalNetworkPermission: Boolean get() = sdkInt >= PlatformApiLevel.ANDROID_17

    /** 扩展运行档尚未迁移到 Android 12；仅在原 Android 14+ 平台启用，避免预热或注册未迁移服务。 */
    @get:androidx.annotation.ChecksSdkIntAtLeast(api = PlatformApiLevel.ANDROID_14)
    val supportsExtendedRuntime: Boolean get() = sdkInt >= PlatformApiLevel.ANDROID_14

    val supportsSkillsCore: Boolean get() = supportsAndroid12Core
    val supportsTextOverlayAssistant: Boolean get() = supportsAndroid12Core
    val supportsMemoryCore: Boolean get() = supportsAndroid12Core

    val coreProfile: CoreFeatureProfile
        get() = CoreFeatureProfile(
            chat = supportsAndroid12Core,
            skills = supportsSkillsCore,
            textOverlayAssistant = supportsTextOverlayAssistant,
            memory = supportsMemoryCore,
        )

    val extendedProfile: ExtendedFeatureProfile
        get() = ExtendedFeatureProfile(
            scheduledTasks = supportsExtendedRuntime,
            mcpServer = supportsExtendedRuntime,
            terminal = supportsExtendedRuntime,
            root = supportsExtendedRuntime,
            speech = supportsExtendedRuntime,
            mindPulse = supportsExtendedRuntime,
            linuxEnvironment = supportsExtendedRuntime,
            skillsPrewarm = supportsExtendedRuntime,
            browser = supportsExtendedRuntime,
            guiVirtualDisplay = supportsExtendedRuntime,
            xposedIntegration = supportsExtendedRuntime,
        )

    fun availability(feature: UnsupportedFeature): FeatureAvailability {
        val required = feature.requiredApiLevel
        val supported = sdkInt >= required
        return FeatureAvailability(
            feature = feature,
            supported = supported,
            requiredApiLevel = required,
            currentSdkInt = sdkInt,
            reason = if (supported) null else UnsupportedReason.PLATFORM_VERSION_TOO_LOW,
        )
    }

    fun isSupported(feature: UnsupportedFeature): Boolean = availability(feature).supported
}
