package io.github.mangi.eta.agent.voice

import io.github.mangi.eta.core.platform.PlatformCapabilities
import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.repository.SpeechSettingsRepository
import io.github.mangi.eta.ui.components.openSpeechSettings
import io.github.mangi.eta.ui.components.SpeechPlaybackErrors
import io.github.mangi.eta.ui.components.LocalSpeechPlayback
import io.github.mangi.eta.ui.components.LocalSpeechPlaybackEnabled
import android.os.PowerManager
import android.Manifest
import android.app.ActivityOptions
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.overlay.AgentOverlayVisibilityPolicy
import io.github.mangi.eta.agent.runtime.OverlayBackDispatcher
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.archive.AgentExternalArchivePayload
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeClient
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.model.AppearanceSettings
import io.github.mangi.eta.data.repository.AppearanceSettingsRepository
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.ui.conversationHandoffStartMode
import io.github.mangi.eta.ui.app.AgentAppTheme
import io.github.mangi.eta.ui.state.AgentRunEventCoalescer
import io.github.mangi.eta.ui.state.AgentRunMessageProjector
import io.github.mangi.eta.ui.model.AgentChatMessageUi
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.SystemNoticeCode
import io.github.mangi.eta.ui.model.UserMessageUi
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled
import io.github.mangi.eta.agent.voice.ui.EtaSpeechPhase
import io.github.mangi.eta.agent.voice.ui.EtaSpeechState
import io.github.mangi.eta.agent.voice.ui.EtaVoicePanel
import io.github.mangi.eta.agent.voice.ui.EtaVoicePhase
import io.github.mangi.eta.agent.voice.ui.EtaVoiceUiState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import io.github.mangi.eta.agent.voice.asr.SpeechInputController
import io.github.mangi.eta.agent.voice.tts.SpeechPlaybackController

/**
 * Eta 数字助理的用户界面窗口。
 *
 * 系统助理会话承接电源键入口并采集上下文；这里固定使用全屏 TYPE_APPLICATION_OVERLAY，
 * 让输入法、动画和厂商助手式浮窗拥有同一个窗口生命周期。
 */
internal class EtaAssistantOverlayService : Service(), LifecycleOwner, SavedStateRegistryOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cancellationExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "EtaAssistantRuntimeCancel")
    }
    private val runtimeClient by lazy { AgentRuntimeClient(applicationContext, AndroidAgentLogger) }
    private val runMessageProjector = AgentRunMessageProjector()
    private val eventCoalescer = AgentRunEventCoalescer()
    private var deltaFlushJob: Job? = null
    private var speechLevel by mutableFloatStateOf(0f)
    private var speechState by mutableStateOf(EtaSpeechState())
    private var speechSettings by mutableStateOf<SpeechSettings?>(null)
    private var speechHeld = false
    private val speechForeground by lazy { AssistantSpeechForeground(this) }
    private var speechInputController: SpeechInputController? = null
    private var playbackController by mutableStateOf<SpeechPlaybackController?>(null)
    private val overlayUriHandler = AssistantOverlayUriHandler(
        startActivity = ::startActivity,
        onOpened = ::dismissAndStop,
        onFailed = { throwable ->
            AndroidAgentLogger.warnThrottled("eta_assistant_overlay_open_uri_failed") {
                "Eta assistant overlay openUri failed: type=${throwable.safeLogType()}"
            }
            Toast.makeText(this, getString(R.string.chat_sources_open_failed), Toast.LENGTH_SHORT).show()
        },
    )
    private var conversationKey = newConversationKey()
    private var conversationHistory = emptyList<AgentModelClient.ConversationMessage>()

    private var windowManager: WindowManager? = null
    private var windowView: ComposeView? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var detachingWindowView: View? = null
    private var detachingAttachListener: View.OnAttachStateChangeListener? = null
    private val windowDetachCallbacks = mutableListOf<(Boolean) -> Unit>()
    private var backDispatcher: OverlayBackDispatcher? = null
    private var runJob: Job? = null
    private var dismissalJob: Job? = null
    private var activeRunId: String? = null
    private var entryGeneration = 0L
    private var presentedEntryGeneration = -1L
    @Volatile
    private var entryShownUptimeMs = 0L
    private var entryInputPending = false
    private var entryEntranceComplete by mutableStateOf(false)
    private var entryContentReady = false
    private var entryScreenContext: EtaAssistantScreenContext? = null
    private var hiddenForForegroundOperation = false
    private var handoffInProgress by mutableStateOf(false)
    private var handoffExitRequested by mutableStateOf(false)
    private val inputText = TextFieldState()
    private var inputFocusRequestKey by mutableIntStateOf(-1)
    private var uiState by mutableStateOf(EtaVoiceUiState())

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    override fun onCreate() {
        super.onCreate()
        activeService = this
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        scope.launch(Dispatchers.Main.immediate) {
            SpeechSettingsRepository.settingsFlow().collect { settings ->
                val wasEnabled = speechSettings?.recognitionEnabled == true
                speechSettings = settings
                if (wasEnabled && !settings.recognitionEnabled) {
                    cancelSpeech()
                    if (windowView != null && activeRunId == null) entryInputPending = true
                }
                presentEntryInput()
            }
        }
    }

    private fun ensureSpeechInput(): SpeechInputController {
        speechInputController?.let { return it }
        val controller = SpeechInputController(
            context = this,
            scope = scope,
            automaticEndpoint = true,
            beforeCapture = speechForeground::recording,
            afterCapture = speechForeground::stop,
            onResult = { text ->
                speechState = EtaSpeechState()
                submitPromptInternal(text, fromSpeech = true)
            },
        )
        speechInputController = controller
        scope.launch(Dispatchers.Main.immediate) {
            controller.state.collect { state ->
                speechLevel = state.level
                if (state.preview.isNotBlank() && state.preview != inputText.text.toString()) {
                    inputText.setTextAndPlaceCursorAtEnd(state.preview)
                }
                speechState = EtaSpeechState(
                    phase = state.phase,
                    // 连接、聆听、识别中的阶段播报由语音条目与波形承担，反馈条只保留错误提示，
                    // 避免与语音界面重复叙事。
                    message = state.error,
                    configureAvailable = state.configureAvailable,
                    feedbackIsError = state.error != null,
                    holdToTalk = speechHeld && state.active,
                )
            }
        }
        return controller
    }

    private fun ensurePlayback(): SpeechPlaybackController =
        playbackController ?: SpeechPlaybackController(
            this,
            scope,
            beforePlayback = speechForeground::playback,
            afterPlayback = speechForeground::stop,
        ).also { playbackController = it }

    private fun stopPlayback() {
        playbackController?.stop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            AssistantSpeechForeground.ACTION_STOP -> {
                speechInputController?.cancel()
                stopPlayback()
            }
            ACTION_SHOW -> showEntry(intent.getStringExtra(EXTRA_SCREEN_CONTEXT_ID))
            ACTION_HANDOFF_READY -> finishHandoff()
            else -> Unit
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        entryGeneration++
        entryShownUptimeMs = 0L
        entryScreenContext?.let(::releaseEntryScreenContext)
        entryScreenContext = null
        dismissalJob?.cancel()
        dismissalJob = null
        deltaFlushJob?.cancel()
        deltaFlushJob = null
        cancelCurrentRun()
        removeWindow()
        releaseWindowOnDestroy()
        entryInputPending = false
        conversationHistory = emptyList()
        inputText.clearText()
        uiState = EtaVoiceUiState()
        speechInputController = null
        playbackController?.stop()
        playbackController = null
        scope.cancel()
        cancellationExecutor.shutdown()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        if (activeService === this) activeService = null
        super.onDestroy()
    }

    private fun showEntry(screenContextId: String?) {
        val availability = assistantOverlayEntryAvailability(
            sdkInt = Build.VERSION.SDK_INT,
            hasOverlayPermission = runCatching { Settings.canDrawOverlays(this) }.getOrDefault(false),
            hasWindowManager = getSystemService(Context.WINDOW_SERVICE) is WindowManager,
        )
        if (availability != AssistantOverlayEntryAvailability.READY) {
            EtaAssistantScreenContexts.release(screenContextId)
            AndroidAgentLogger.warnThrottled("eta_assistant_overlay_unavailable") {
                "Eta assistant overlay unavailable: reason=$availability"
            }
            showOverlayFailureToast(availability)
            stopSelf()
            return
        }
        // 长按电源键的按下/松开或双路派发可能跨越 1s 去重窗后再次到达，
        // 浮窗仍处于刚唤起的初始空闲态时直接合并，避免重建窗口重播入场光效。
        if (isFreshVisibleEntry()) {
            if (entryScreenContext == null && screenContextId != null) {
                entryScreenContext = EtaAssistantScreenContexts.find(screenContextId)
            } else if (entryScreenContext?.id != screenContextId) {
                EtaAssistantScreenContexts.release(screenContextId)
            }
            return
        }
        dismissalJob?.cancel()
        dismissalJob = null
        cancelCurrentRun()
        if (entryScreenContext?.id != screenContextId) {
            entryScreenContext?.let(::releaseEntryScreenContext)
            entryScreenContext = EtaAssistantScreenContexts.find(screenContextId)
        }
        removeWindow()
        val generation = ++entryGeneration
        presentedEntryGeneration = -1L
        entryInputPending = true
        entryEntranceComplete = false
        entryContentReady = false
        inputFocusRequestKey = -1
        inputText.clearText()
        conversationKey = newConversationKey()
        conversationHistory = emptyList()
        uiState = EtaVoiceUiState()
        hiddenForForegroundOperation = false
        handoffInProgress = false
        handoffExitRequested = false
        presentEntry(generation)
    }

    private fun presentEntry(generation: Long) {
        if (generation != entryGeneration || presentedEntryGeneration == generation) return
        presentedEntryGeneration = generation
        if (!showWindow()) {
            entryShownUptimeMs = 0L
            stopSelf()
            return
        }
        entryShownUptimeMs = SystemClock.uptimeMillis()
        presentEntryInput()
    }

    private fun isFreshVisibleEntry(nowUptimeMs: Long = SystemClock.uptimeMillis()): Boolean =
        shouldCoalesceFreshEntry(
            hasWindow = windowView != null,
            isDetaching = detachingWindowView != null,
            isDismissing = dismissalJob != null,
            hiddenForForegroundOperation = hiddenForForegroundOperation,
            handoffInProgress = handoffInProgress,
            handoffExitRequested = handoffExitRequested,
            hasActiveRun = activeRunId != null,
            hasMessages = uiState.messages.isNotEmpty(),
            entryShownUptimeMs = entryShownUptimeMs,
            nowUptimeMs = nowUptimeMs,
        )

    private fun presentEntryInput() {
        if (!entryInputPending || windowView == null || activeRunId != null) return
        val settings = speechSettings ?: return
        val speechSupported = supportsAssistantOverlaySpeech(Build.VERSION.SDK_INT)
        val canRecord = speechSupported && settings.recognitionEnabled &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        // 文字模式先完成唤醒光效和输入栏显现，最后才交接焦点并请求键盘。
        if (!canRecord && (!entryEntranceComplete || !entryContentReady)) return
        entryInputPending = false
        if (canRecord) {
            startSpeech()
        } else {
            if (speechSupported && settings.recognitionEnabled) {
                speechState = EtaSpeechState(errorRes = R.string.voice_audio_permission)
            }
            showKeyboard()
        }
    }

    private fun startSpeech(holdToTalk: Boolean = false) {
        if (activeRunId != null || speechSettings?.recognitionEnabled != true) return
        if (!supportsAssistantOverlaySpeech(Build.VERSION.SDK_INT)) {
            speechState = EtaSpeechState(errorRes = R.string.status_unsupported)
            return
        }
        entryInputPending = false
        stopPlayback()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                dismissAndStop()
            } catch (_: RuntimeException) {
                speechState = EtaSpeechState(errorRes = R.string.voice_audio_permission)
            }
            return
        }
        inputFocusRequestKey = -1
        inputText.clearText()
        updateSoftInput(visible = false)
        windowView?.let { view ->
            (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(view.windowToken, 0)
            view.clearFocus()
        }
        speechLevel = 0f
        speechHeld = holdToTalk
        speechState = EtaSpeechState(phase = EtaSpeechPhase.STARTING, holdToTalk = holdToTalk)
        runCatching { ensureSpeechInput() }.onSuccess { controller ->
            controller.start(holdToTalk = holdToTalk)
        }.onFailure { failure ->
            AndroidAgentLogger.warnThrottled("eta_assistant_speech_unavailable") {
                "Eta assistant speech unavailable: type=${failure.safeLogType()}"
            }
            speechState = EtaSpeechState(errorRes = R.string.status_unsupported)
        }
    }

    private fun cancelSpeech() {
        speechInputController?.cancel()
        speechHeld = false
        speechState = EtaSpeechState()
    }

    private fun switchToKeyboard() {
        speechInputController?.cancel()
        speechState = EtaSpeechState()
        showKeyboard()
    }

    private fun showWindow(): Boolean {
        if (windowView != null) return true
        val generation = entryGeneration
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm == null) {
            AndroidAgentLogger.warnThrottled("eta_assistant_overlay_window_service_missing") {
                "Eta assistant overlay window service unavailable"
            }
            showOverlayFailureToast(AssistantOverlayEntryAvailability.WINDOW_UNAVAILABLE)
            return false
        }
        val speechSupported = supportsAssistantOverlaySpeech(Build.VERSION.SDK_INT)
        val view = try {
            createComposeView {
                val appearance by AppearanceSettingsRepository.settingsFlow()
                    .collectAsStateWithLifecycle(initialValue = AppearanceSettings())
                val activePlayback = playbackController
                AgentAppTheme(
                    appearance = appearance,
                    applyDensityScale = false,
                ) {
                    // ColorOS 在 Overlay 窗口切换期间可能短暂使用软件画布；RuntimeShader
                    // 无法在该画布绘制，因此浮窗统一使用 Miuix 的圆角回退路径。
                    CompositionLocalProvider(
                        LocalSquircleEnabled provides false,
                        LocalSpeechPlayback provides activePlayback,
                        LocalSpeechPlaybackEnabled provides (
                            activePlayback != null && speechSettings?.let { it.tts != TtsProvider.NONE } == true
                        ),
                        LocalUriHandler provides overlayUriHandler,
                    ) {
                        if (activePlayback != null) {
                            SpeechPlaybackErrors(activePlayback)
                        }
                        EtaVoicePanel(
                            state = uiState,
                            speech = speechState,
                            recognitionEnabled = speechSettings?.let { speechSupported && it.recognitionEnabled },
                            entranceComplete = entryEntranceComplete,
                            onEntranceFinished = {
                                if (generation == entryGeneration) {
                                    entryEntranceComplete = true
                                    presentEntryInput()
                                }
                            },
                            onContentReady = {
                                if (generation == entryGeneration) {
                                    entryContentReady = true
                                    presentEntryInput()
                                }
                            },
                            onInputFocus = {
                                entryInputPending = false
                                if (!speechState.active && speechState.hasFeedback) {
                                    speechState = EtaSpeechState()
                                }
                            },
                            speechLevel = { speechLevel },
                            onMicrophone = ::startSpeech,
                            onCancelSpeech = ::cancelSpeech,
                            onFinishSpeech = { speechInputController?.finish() },
                            onOpenSpeechSettings = {
                                openSpeechSettings(this)
                                dismissAndStop()
                            },
                            onKeyboard = ::switchToKeyboard,
                            input = inputText,
                            inputFocusRequestKey = inputFocusRequestKey,
                            onInputEdited = {
                                if (!speechState.active && speechState.hasFeedback) {
                                    speechState = EtaSpeechState()
                                }
                            },
                            onSuggestionClick = ::submitPrompt,
                            onSubmit = ::submitInput,
                            onStop = ::stopCurrentRun,
                            onClose = ::dismissAndStop,
                            canOpenConversation = assistantOverlayCanOpenConversation(
                                hasActiveRun = activeRunId != null,
                                messages = uiState.messages,
                            ),
                            handoffRunning = handoffInProgress,
                            exitRequested = handoffExitRequested,
                            onOpenConversation = ::openConversation,
                        )
                    }
                }
            }
        } catch (failure: RuntimeException) {
            AndroidAgentLogger.warnThrottled("eta_assistant_overlay_create_failed") {
                "Eta assistant overlay create failed: type=${failure.safeLogType()}"
            }
            showOverlayFailureToast(AssistantOverlayEntryAvailability.UNSUPPORTED)
            return false
        }
        // 窗口由 Service 通过 WindowManager 挂载，Activity.setShowWhenLocked 无法作用于该窗口。
        @Suppress("DEPRECATION")
        val showWhenLocked = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                showWhenLocked or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            dimAmount = 0f
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            title = "EtaAssistantOverlay"
        }
        val added = runCatching { wm.addView(view, params) }
        if (added.isFailure) {
            val failure = added.exceptionOrNull()
            AndroidAgentLogger.warnThrottled("eta_assistant_overlay_add_failed") {
                "Eta assistant overlay addView failed: type=${failure?.safeLogType()}"
            }
            runCatching { view.disposeComposition() }
            val reason = if (failure is SecurityException) {
                AssistantOverlayEntryAvailability.PERMISSION_MISSING
            } else {
                AssistantOverlayEntryAvailability.UNSUPPORTED
            }
            showOverlayFailureToast(reason)
            return false
        }
        windowManager = wm
        windowView = view
        windowParams = params
        registerSystemBackCallback(view)
        view.requestFocus()
        return true
    }

    private fun createComposeView(content: @Composable () -> Unit): ComposeView {
        val view = ComposeView(this)
        try {
            view.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            view.isFocusableInTouchMode = true
            view.setViewTreeLifecycleOwner(this)
            view.setViewTreeSavedStateRegistryOwner(this)
            view.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            view.setContent(content)
        } catch (failure: RuntimeException) {
            runCatching { view.disposeComposition() }
            throw failure
        }
        return view
    }

    private fun registerSystemBackCallback(view: View) {
        unregisterSystemBackCallback()
        val dispatcher = OverlayBackDispatcher(view, ::dismissAndStop)
        dispatcher.register()
        backDispatcher = dispatcher
    }

    private fun unregisterSystemBackCallback() {
        backDispatcher?.unregister()
        backDispatcher = null
    }

    private fun showOverlayFailureToast(reason: AssistantOverlayEntryAvailability) {
        val messageRes = when (reason) {
            AssistantOverlayEntryAvailability.PERMISSION_MISSING -> R.string.permission_overlay_summary
            AssistantOverlayEntryAvailability.UNSUPPORTED,
            AssistantOverlayEntryAvailability.WINDOW_UNAVAILABLE,
            -> R.string.status_unsupported
            AssistantOverlayEntryAvailability.READY -> return
        }
        runCatching {
            Toast.makeText(this, getString(messageRes), Toast.LENGTH_LONG).show()
        }
    }

    private fun showKeyboard() {
        entryInputPending = false
        uiState = uiState.copy(phase = EtaVoicePhase.READY)
        updateSoftInput(visible = true)
        inputFocusRequestKey++
    }

    private fun submitInput() {
        val prompt = inputText.text.toString().trim()
        if (prompt.isBlank() || activeRunId != null) return
        submitPrompt(prompt)
    }

    private fun submitPrompt(prompt: String) = submitPromptInternal(prompt, fromSpeech = false)

    private fun submitPromptInternal(prompt: String, fromSpeech: Boolean) {
        val normalized = prompt.trim()
        if (normalized.isBlank() || activeRunId != null) return
        entryInputPending = false
        inputFocusRequestKey = -1
        speechInputController?.cancel()
        speechState = EtaSpeechState()
        stopPlayback()
        val capture = takeEntryScreenContextForTurn()
        val sessionConversationKey = conversationKey
        val priorHistory = conversationHistory
        inputText.clearText()
        activeRunId = UUID.randomUUID().toString()
        val runId = activeRunId ?: return
        uiState = uiState.copy(
            phase = EtaVoicePhase.PROCESSING,
            messages = uiState.messages + UserMessageUi(
                id = "user-$runId",
                content = normalized,
            ),
        )
        updateSoftInput(visible = false)
        runJob = scope.launch {
            val speechConfig = if (fromSpeech) SpeechSettingsRepository.settings() else null
            val screen = consumeEntryScreenContext(capture)
            val runImages = listOfNotNull(screen.image)
            val config = AgentModelClient.loadConfig()
            val outcome = runtimeClient.run(
                request = AgentRuntimeWire.RunRequest(
                    runId = runId,
                    prompt = normalized,
                    assistantScreenContext = screen.text,
                    config = config,
                    images = runImages,
                    history = priorHistory,
                    modelSessionId = sessionConversationKey,
                    handoff = buildAssistantOverlayHandoff(
                        conversationKey = sessionConversationKey,
                        runId = runId,
                        prompt = normalized,
                    ),
                ),
                onEvent = { event -> handleRuntimeEvent(runId, event) },
            )
            val result = (outcome as? AgentRuntimeClient.RunOutcome.Completed)?.result
                ?: return@launch
            val shouldStopAfterResult = withContext(Dispatchers.Main.immediate) {
                if (activeRunId != runId) return@withContext false
                flushPendingDelta(runId)
                activeRunId = null
                runJob = null
                if (result.contextSnapshot != null) {
                    conversationHistory = result.contextSnapshot.messages
                } else if (result.ok) {
                    conversationHistory = conversationHistory +
                        AgentModelClient.buildUserHistoryMessage(normalized, runImages) + result.transcript
                }
                uiState = uiState.copy(
                    phase = assistantOverlayPhaseAfterResult(result.ok),
                    messages = finishRunMessages(runId, result),
                )
                if (!hiddenForForegroundOperation && windowView?.isShown == true && result.ok &&
                    supportsAssistantOverlaySpeech(Build.VERSION.SDK_INT) &&
                    getSystemService(PowerManager::class.java).isInteractive &&
                    speechConfig?.autoSpeak == true && speechConfig.tts != TtsProvider.NONE) {
                    val messageId = uiState.messages.filterIsInstance<AgentMessageUi>().lastOrNull()?.id ?: runId
                    runCatching { ensurePlayback() }
                        .onSuccess { controller ->
                            controller.speak(messageId, result.content, settings = speechConfig)
                        }
                        .onFailure { failure ->
                            AndroidAgentLogger.warnThrottled("eta_assistant_playback_unavailable") {
                                "Eta assistant playback unavailable: type=${failure.safeLogType()}"
                            }
                        }
                }
                if (!hiddenForForegroundOperation) {
                    updateSoftInput(visible = false)
                }
                hiddenForForegroundOperation
            }
            runtimeClient.ackResult(runId)
            if (shouldStopAfterResult) {
                withContext(Dispatchers.Main.immediate) {
                    if (activeRunId == null) {
                        removeWindow()
                        stopSelf()
                    }
                }
            }
        }.also { job ->
            if (capture != null) {
                job.invokeOnCompletion { releaseEntryScreenContext(capture) }
            }
        }
    }

    private fun takeEntryScreenContextForTurn(): EtaAssistantScreenContext? {
        val current = entryScreenContext
        entryScreenContext = null
        if (current == null) return null
        if (!shouldAttachEntryScreenContext(
                hasMessages = uiState.messages.isNotEmpty(),
                hasHistory = conversationHistory.isNotEmpty(),
            )
        ) {
            releaseEntryScreenContext(current)
            return null
        }
        return current
    }

    private fun handleRuntimeEvent(runId: String, event: AgentEvent) {
        scope.launch(Dispatchers.Main.immediate) {
            if (activeRunId != runId) return@launch
            if (AgentOverlayVisibilityPolicy.shouldDismissEntrySurfaceFor(event)) {
                hideForForegroundOperation()
            }
            if (event is AgentEvent.AssistantBlockDelta) {
                if (event.kind == AgentEvent.AssistantBlockKind.TOOL_CALL || event.delta.isEmpty()) return@launch
                eventCoalescer.append(runId, event)?.let { ready ->
                    uiState = projectRuntimeEvent(runId, ready, uiState)
                }
                if (deltaFlushJob?.isActive != true) {
                    deltaFlushJob = scope.launch(Dispatchers.Main.immediate) {
                        delay(50)
                        deltaFlushJob = null
                        if (activeRunId == runId) flushPendingDelta(runId)
                    }
                }
            } else {
                flushPendingDelta(runId)
                uiState = projectRuntimeEvent(runId, event, uiState)
            }
        }
    }

    private fun flushPendingDelta(runId: String) {
        deltaFlushJob?.cancel()
        deltaFlushJob = null
        eventCoalescer.flush(runId)?.let { event ->
            uiState = projectRuntimeEvent(runId, event, uiState)
        }
    }

    private fun projectRuntimeEvent(
        runId: String,
        event: AgentEvent,
        state: EtaVoiceUiState,
    ): EtaVoiceUiState {
        var messages = runMessageProjector.applyEvent(runId, event, state.messages)
        if (event is AgentEvent.UserSupplementReceived) {
            val id = "user-$runId-supplement-${event.index}"
            if (messages.none { it.id == id }) {
                messages = messages + UserMessageUi(id = id, content = event.text)
            }
        }
        return state.copy(
            messages = messages,
            phase = assistantOverlayPhaseAfterEvent(state.phase, event),
        )
    }

    private fun finishRunMessages(
        runId: String,
        result: AgentRuntimeWire.RunResult,
    ): List<AgentChatMessageUi> {
        var messages = runMessageProjector.finalizeText(
            runId,
            runMessageProjector.finalizeThinking(runId, uiState.messages),
        )
        if (!result.ok) {
            messages = runMessageProjector.failRunningTools(
                result.error ?: SYNTHETIC_RUNTIME_FAILED,
                messages,
            )
        }
        val notice = when {
            result.ok && result.content.isBlank() -> SystemNoticeCode.EmptyResult
            !result.ok && (
                result.error == LEGACY_STOPPED_ERROR ||
                    result.error == SYNTHETIC_STOPPED ||
                    result.error == "Stopped" ||
                    result.error == getString(R.string.runtime_err_stopped)
                ) -> SystemNoticeCode.Stopped
            !result.ok -> SystemNoticeCode.RuntimeFailed
            else -> null
        }
        messages = AgentRunMessageProjector.applyResult(
            runId, messages, result.content, notice,
            detail = result.error.takeIf { notice == SystemNoticeCode.RuntimeFailed },
        )
        runMessageProjector.clearRun(runId)
        return messages
    }

    private fun stopCurrentRun() {
        val runId = activeRunId
        if (runId != null) {
            flushPendingDelta(runId)
            activeRunId = null
            requestRuntimeCancellation(runId)
            runJob?.cancel()
            runJob = null
            uiState = uiState.copy(
                phase = EtaVoicePhase.READY,
                messages = runMessageProjector.failRunningTools(
                    SYNTHETIC_STOPPED,
                    runMessageProjector.finalizeText(
                        runId,
                        runMessageProjector.finalizeThinking(runId, uiState.messages),
                    ),
                ),
            )
            runMessageProjector.clearRun(runId)
            updateSoftInput(visible = true)
            inputFocusRequestKey++
        } else {
            dismissAndStop()
        }
    }

    private fun cancelCurrentRun() {
        stopPlayback()
        cancelSpeech()
        val runId = activeRunId ?: return
        flushPendingDelta(runId)
        activeRunId = null
        requestRuntimeCancellation(runId)
        runJob?.cancel()
        runJob = null
        eventCoalescer.flush(runId)
        runMessageProjector.clearRun(runId)
    }

    private fun requestRuntimeCancellation(runId: String) {
        runCatching {
            cancellationExecutor.execute { runtimeClient.cancelRun(runId) }
        }
    }

    private fun updateSoftInput(visible: Boolean) {
        val wm = windowManager ?: return
        val view = windowView ?: return
        val params = windowParams ?: return
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
            if (visible) {
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
            } else {
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            }
        runCatching { wm.updateViewLayout(view, params) }
    }

    private fun hideForForegroundOperation(onComplete: ((Boolean) -> Unit)? = null) {
        hiddenForForegroundOperation = true
        EtaVoiceInteractionSession.requestHideForForegroundOperation(this)
        removeWindow(onComplete)
    }

    private fun removeWindow(onComplete: ((Boolean) -> Unit)? = null) {
        entryShownUptimeMs = 0L
        entryInputPending = false
        stopPlayback()
        cancelSpeech()
        unregisterSystemBackCallback()
        detachingWindowView?.let { detachingView ->
            onComplete?.let(windowDetachCallbacks::add)
            if (!detachingView.isAttachedToWindow) {
                finishWindowDetach(success = true)
            }
            return
        }

        val view = windowView
        val wm = windowManager
        if (view == null || wm == null || !view.isAttachedToWindow) {
            if (view != null) {
                runCatching { view.disposeComposition() }
            }
            windowView = null
            windowParams = null
            windowManager = null
            onComplete?.invoke(true)
            return
        }

        onComplete?.let(windowDetachCallbacks::add)
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit

            override fun onViewDetachedFromWindow(view: View) {
                view.removeOnAttachStateChangeListener(this)
                finishWindowDetach(success = true)
            }
        }
        detachingWindowView = view
        detachingAttachListener = attachListener
        view.addOnAttachStateChangeListener(attachListener)

        val removed = runCatching {
            (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(view.windowToken, 0)
            wm.removeView(view)
            view.disposeComposition()
            true
        }.getOrElse { throwable ->
            view.removeOnAttachStateChangeListener(attachListener)
            if (detachingWindowView === view) {
                detachingWindowView = null
                detachingAttachListener = null
            }
            AndroidAgentLogger.warnThrottled("eta_assistant_overlay_remove_failed") {
                "Eta assistant overlay removeView failed: type=${throwable.safeLogType()}"
            }
            false
        }
        if (!removed) {
            finishWindowDetach(success = false)
            return
        }

        windowView = null
        windowParams = null
        windowManager = null
        if (!view.isAttachedToWindow) {
            view.removeOnAttachStateChangeListener(attachListener)
            finishWindowDetach(success = true)
        }
    }

    private fun releaseWindowOnDestroy() {
        unregisterSystemBackCallback()
        detachingWindowView?.let { view ->
            detachingAttachListener?.let(view::removeOnAttachStateChangeListener)
            runCatching { view.disposeComposition() }
        }
        detachingAttachListener = null
        detachingWindowView = null
        windowView?.let { view ->
            windowManager?.let { wm -> runCatching { wm.removeView(view) } }
            runCatching { view.disposeComposition() }
        }
        windowView = null
        windowParams = null
        windowManager = null
        finishWindowDetach(success = false)
    }

    private fun finishWindowDetach(success: Boolean) {
        detachingWindowView = null
        detachingAttachListener = null
        val callbacks = windowDetachCallbacks.toList()
        windowDetachCallbacks.clear()
        callbacks.forEach { callback -> callback(success) }
    }

    private fun dismissAndStop() {
        if (dismissalJob?.isActive == true) return
        entryGeneration++
        entryScreenContext?.let(::releaseEntryScreenContext)
        entryScreenContext = null
        cancelCurrentRun()
        handoffExitRequested = true
        dismissalJob = scope.launch(Dispatchers.Main.immediate) {
            delay(HANDOFF_EXIT_DURATION_MS)
            removeWindow()
            stopSelf()
        }
    }

    private fun openConversation() {
        if (handoffInProgress || !assistantOverlayCanOpenConversation(activeRunId != null, uiState.messages)) return
        handoffInProgress = true
        AndroidAgentLogger.info("Eta assistant handoff requested")
        updateSoftInput(visible = false)
        val intent = Intent(this, MainActivity::class.java)
            .setAction(ACTION_OPEN_CONVERSATION)
            .putExtra(EXTRA_CONVERSATION_KEY, conversationKey)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION,
            )
        runCatching {
            val creatorOptions = ActivityOptions.makeBasic().apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    pendingIntentCreatorBackgroundActivityStartMode = conversationHandoffStartMode()
                }
            }
            val pendingIntent = PendingIntent.getActivity(
                this,
                HANDOFF_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                creatorOptions.toBundle(),
            )
            val senderOptions = ActivityOptions.makeBasic().apply {
                pendingIntentBackgroundActivityStartMode = conversationHandoffStartMode()
            }
            pendingIntent.send(this, 0, null, null, null, null, senderOptions.toBundle())
        }.onFailure { failure ->
            handoffInProgress = false
            AndroidAgentLogger.warn("Eta assistant handoff activity launch failed: type=${failure.safeLogType()}")
            return
        }
        scope.launch(Dispatchers.Main.immediate) {
            delay(HANDOFF_TIMEOUT_MS)
            if (handoffInProgress) {
                AndroidAgentLogger.warn("Eta assistant handoff timed out waiting for chat")
                handoffInProgress = false
            }
        }
    }

    private fun finishHandoff() {
        if (!handoffInProgress) return
        if (handoffExitRequested) return
        AndroidAgentLogger.info("Eta assistant handoff chat ready")
        handoffExitRequested = true
        scope.launch(Dispatchers.Main.immediate) {
            delay(HANDOFF_EXIT_DURATION_MS)
            handoffInProgress = false
            removeWindow()
            stopSelf()
        }
    }

    internal companion object {
        const val ACTION_SHOW = "io.github.mangi.eta.agent.voice.SHOW"
        const val ACTION_OPEN_CONVERSATION = "io.github.mangi.eta.agent.voice.OPEN_CONVERSATION"
        const val EXTRA_CONVERSATION_KEY = "io.github.mangi.eta.agent.voice.extra.CONVERSATION_KEY"
        private const val EXTRA_SCREEN_CONTEXT_ID = "assistant_screen_context_id"
        private const val ACTION_HANDOFF_READY = "io.github.mangi.eta.agent.voice.HANDOFF_READY"
        private const val HANDOFF_TIMEOUT_MS = 5_000L
        private const val HANDOFF_EXIT_DURATION_MS = 220L
        private const val HANDOFF_REQUEST_CODE = 0x455441
        private const val LEGACY_STOPPED_ERROR = "已停止"
        private const val SYNTHETIC_STOPPED = "eta_status:stopped"
        private const val SYNTHETIC_RUNTIME_FAILED = "eta_status:runtime_failed"
        private const val FOREGROUND_DISMISS_TIMEOUT_MS = 2_000L
        internal const val FRESH_ENTRY_COALESCE_WINDOW_MS = 5_000L
        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile
        private var activeService: EtaAssistantOverlayService? = null

        fun hasFreshVisibleEntry(nowUptimeMs: Long = SystemClock.uptimeMillis()): Boolean =
            activeService?.isFreshVisibleEntry(nowUptimeMs) == true

        private fun newConversationKey(): String = "eta_assistant_${UUID.randomUUID()}"

        /** 仅在一次悬浮窗会话的首轮提问附带唤醒时的屏幕上下文，继续对话不再重复发送。 */
        internal fun shouldAttachEntryScreenContext(
            hasMessages: Boolean,
            hasHistory: Boolean,
        ): Boolean = !hasMessages && !hasHistory

        internal suspend fun consumeEntryScreenContext(
            capture: EtaAssistantScreenContext?,
        ): EtaAssistantScreenContext.Snapshot {
            if (capture == null) return EtaAssistantScreenContext.Snapshot()
            return try {
                capture.snapshot()
            } finally {
                releaseEntryScreenContext(capture)
            }
        }

        private fun releaseEntryScreenContext(capture: EtaAssistantScreenContext) {
            EtaAssistantScreenContexts.release(capture.id)
            capture.close()
        }

        internal fun shouldCoalesceFreshEntry(
            hasWindow: Boolean,
            isDetaching: Boolean,
            isDismissing: Boolean,
            hiddenForForegroundOperation: Boolean,
            handoffInProgress: Boolean,
            handoffExitRequested: Boolean,
            hasActiveRun: Boolean,
            hasMessages: Boolean,
            entryShownUptimeMs: Long,
            nowUptimeMs: Long,
            coalesceWindowMs: Long = FRESH_ENTRY_COALESCE_WINDOW_MS,
        ): Boolean {
            if (!hasWindow || isDetaching || isDismissing) return false
            if (hiddenForForegroundOperation || handoffInProgress || handoffExitRequested) return false
            if (hasActiveRun || hasMessages) return false
            if (entryShownUptimeMs <= 0L) return false
            return nowUptimeMs - entryShownUptimeMs in 0L..coalesceWindowMs
        }

        /**
         * Eta 自己拥有入口浮层，直接关闭并等待具体 View detach；不能按包名猜测，
         * 因为入口、Runtime 与结果浮层都属于同一个包。
         */
        fun dismissForForegroundOperation(context: Context): Boolean {
            val service = activeService
            if (service == null) {
                EtaVoiceInteractionSession.requestHideForForegroundOperation(context)
                return true
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                service.hideForForegroundOperation()
                return service.windowView == null && service.detachingWindowView == null
            }

            val completed = CountDownLatch(1)
            val dismissed = AtomicBoolean(false)
            mainHandler.post {
                val current = activeService
                if (current == null) {
                    EtaVoiceInteractionSession.requestHideForForegroundOperation(context)
                    dismissed.set(true)
                    completed.countDown()
                } else if (current !== service) {
                    completed.countDown()
                } else {
                    current.hideForForegroundOperation { success ->
                        dismissed.set(success)
                        completed.countDown()
                    }
                }
            }
            return try {
                completed.await(FOREGROUND_DISMISS_TIMEOUT_MS, TimeUnit.MILLISECONDS) &&
                    dismissed.get()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }

        fun show(context: Context, screenContextId: String?) {
            val appContext = context.applicationContext
            runCatching {
                appContext.startService(
                    Intent(appContext, EtaAssistantOverlayService::class.java)
                        .setAction(ACTION_SHOW)
                        .putExtra(EXTRA_SCREEN_CONTEXT_ID, screenContextId),
                )
            }.onFailure { failure ->
                EtaAssistantScreenContexts.release(screenContextId)
                AndroidAgentLogger.warnThrottled("eta_assistant_overlay_start_failed") {
                    "Eta assistant overlay start failed: type=${failure.safeLogType()}"
                }
                runCatching {
                    Toast.makeText(appContext, appContext.getString(R.string.status_unsupported), Toast.LENGTH_LONG)
                        .show()
                }
            }
        }

        fun dismiss(context: Context) {
            runCatching {
                context.applicationContext.stopService(
                    Intent(context.applicationContext, EtaAssistantOverlayService::class.java),
                )
            }.onFailure { failure ->
                AndroidAgentLogger.warnThrottled("eta_assistant_overlay_stop_failed") {
                    "Eta assistant overlay stop failed: type=${failure.safeLogType()}"
                }
            }
        }

        fun notifyHandoffReady(context: Context) {
            runCatching {
                context.applicationContext.startService(
                    Intent(context.applicationContext, EtaAssistantOverlayService::class.java)
                        .setAction(ACTION_HANDOFF_READY),
                )
            }.onFailure { failure ->
                AndroidAgentLogger.warnThrottled("eta_assistant_handoff_notify_failed") {
                    "Eta assistant handoff notify failed: type=${failure.safeLogType()}"
                }
            }
        }
    }
}

internal enum class AssistantOverlayEntryAvailability {
    READY,
    UNSUPPORTED,
    PERMISSION_MISSING,
    WINDOW_UNAVAILABLE,
}

/** 悬浮助手入口可用性；API 31 起提供文本浮窗，权限或窗口服务缺失时给出稳定状态。 */
internal fun assistantOverlayEntryAvailability(
    sdkInt: Int,
    hasOverlayPermission: Boolean,
    hasWindowManager: Boolean,
): AssistantOverlayEntryAvailability = when {
    !PlatformCapabilities { sdkInt }.supportsTextOverlayAssistant ->
        AssistantOverlayEntryAvailability.UNSUPPORTED
    !hasOverlayPermission -> AssistantOverlayEntryAvailability.PERMISSION_MISSING
    !hasWindowManager -> AssistantOverlayEntryAvailability.WINDOW_UNAVAILABLE
    else -> AssistantOverlayEntryAvailability.READY
}

/** 语音/ASR/TTS 属于延后扩展能力；Android 12 核心档保持纯文本浮窗，避免初始化语音前台服务与识别/合成。 */
internal fun supportsAssistantOverlaySpeech(sdkInt: Int): Boolean =
    PlatformCapabilities { sdkInt }.supportsExtendedRuntime

internal fun assistantOverlayPhaseAfterEvent(
    current: EtaVoicePhase,
    event: AgentEvent,
): EtaVoicePhase = when (event) {
    is AgentEvent.RunFailed -> EtaVoicePhase.ERROR
    else -> current
}

internal fun assistantOverlayPhaseAfterResult(ok: Boolean): EtaVoicePhase =
    if (ok) EtaVoicePhase.READY else EtaVoicePhase.ERROR

internal fun assistantOverlayCanOpenConversation(
    hasActiveRun: Boolean,
    messages: List<AgentChatMessageUi>,
): Boolean = !hasActiveRun && messages.any { message ->
    message is AgentMessageUi && message.content.isNotBlank()
}

/** 统一构造浮窗运行 handoff，确保请求、归档与主界面跳转共享同一会话键。 */
internal fun buildAssistantOverlayHandoff(
    conversationKey: String,
    runId: String,
    prompt: String,
): AgentRuntimeWire.EntryHandoff {
    val payload = AgentExternalArchivePayload(
        userText = prompt,
        conversationKey = conversationKey,
        title = prompt.take(40),
    )
    return AgentRuntimeWire.EntryHandoff(
        id = "$conversationKey:$runId",
        source = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
        payload = payload.toJson(),
        dismissEntrySurfaceOnForegroundOperation = true,
    )
}

/** 仅允许浮窗内的外部网页链接跳转，并显式附加 `FLAG_ACTIVITY_NEW_TASK` 适配 Service Context。 */
internal fun buildOverlayWebUriIntent(rawUri: String): Intent? {
    val normalized = rawUri.trim()
    if (normalized.isEmpty()) return null
    val uri = runCatching { Uri.parse(normalized) }.getOrNull() ?: return null
    val scheme = uri.scheme.orEmpty()
    if (!scheme.equals("https", ignoreCase = true) && !scheme.equals("http", ignoreCase = true)) {
        return null
    }
    if (uri.host.isNullOrBlank()) return null
    return Intent(Intent.ACTION_VIEW, uri).apply {
        addCategory(Intent.CATEGORY_BROWSABLE)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

internal class AssistantOverlayUriHandler(
    private val startActivity: (Intent) -> Unit,
    private val onOpened: () -> Unit,
    private val onFailed: (Throwable) -> Unit = {},
) : UriHandler {
    override fun openUri(uri: String) {
        val intent = buildOverlayWebUriIntent(uri) ?: return
        runCatching { startActivity(intent) }
            .onSuccess { onOpened() }
            .onFailure(onFailed)
    }
}
