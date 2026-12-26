package com.skytap.mobile.controller

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.content.ContextCompat
import com.skytap.core.agent.ActionExecutor
import com.skytap.core.agent.AgentEvent
import com.skytap.core.agent.AgentLoop
import com.skytap.core.agent.ConfirmTarget
import com.skytap.core.agent.ConfirmationHandler
import com.skytap.core.agent.ExecutionResult
import com.skytap.core.agent.ScreenObserver
import com.skytap.core.commands.MobileCommand
import com.skytap.core.model.AgentMode
import com.skytap.core.model.CompanionState
import com.skytap.core.model.ProviderVendor
import com.skytap.core.model.RectPx
import com.skytap.core.model.RunStepLog
import com.skytap.core.model.ScreenFrame
import com.skytap.core.model.SessionHistoryEntry
import com.skytap.core.model.SkyTapConfig
import com.skytap.core.model.UiElement
import com.skytap.core.providers.ProviderFactory
import com.skytap.core.safety.Redactor
import com.skytap.mobile.BuildConfig
import com.skytap.mobile.data.ConfigStore
import com.skytap.mobile.data.LocalRunHistoryStore
import com.skytap.mobile.data.SecureKeyStore
import com.skytap.mobile.overlay.FloatingCompanionService
import com.skytap.mobile.overlay.OverlayCanvasView
import com.skytap.mobile.service.ScreenCaptureService
import com.skytap.mobile.service.SkyTapAccessibilityService
import com.skytap.mobile.voice.VoiceManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class InstalledAppInfo(
    val packageName: String,
    val label: String
)

data class AnswerCardState(
    val markdown: String,
    val isError: Boolean = false,
    val id: Long = System.nanoTime()
)

data class PendingConfirmation(
    val summary: String,
    val reason: String,
    val alwaysAsk: Boolean,
    val timeoutMs: Long,
    private val deferred: CompletableDeferred<Boolean>,
    val target: ConfirmTarget? = null,
    val timeoutSec: Int = 10,
    val shownAtMs: Long = safeUptimeMillis()
) {
    fun resolve(approved: Boolean) {
        deferred.complete(approved)
    }
}

data class ReadinessStatus(
    val accessibilityEnabled: Boolean = false,
    val overlayPermissionGranted: Boolean = false,
    val microphoneGranted: Boolean = false,
    val screenCaptureActive: Boolean = false,
    val overlayActive: Boolean = false,
    val providerKeyReady: Boolean = true
) {
    val liveControlReady: Boolean
        get() = accessibilityEnabled && providerKeyReady
}

data class SkyTapUiState(
    val config: SkyTapConfig = SkyTapConfig(),
    val readiness: ReadinessStatus = ReadinessStatus(),
    val companionState: CompanionState = CompanionState.IDLE,
    val statusDetail: String = "Ready",
    val isRunning: Boolean = false,
    val isListening: Boolean = false,
    val liveTranscript: String = "",
    val latestReply: String = "",
    val currentRunSteps: List<RunStepLog> = emptyList(),
    val recentHistory: List<RunStepLog> = emptyList(),
    val pendingConfirmation: PendingConfirmation? = null,
    val savedKeyVendors: Set<ProviderVendor> = emptySet(),
    val answerCard: AnswerCardState? = null,
    val confirmTarget: ConfirmTarget? = null,
    val hasGuideMarks: Boolean = false,
    val runStartedAtMs: Long? = null,
    val visionHintBanner: String? = null,
    val sessionHistoryCount: Int = 0
)

internal fun safeUptimeMillis(): Long = try {
    SystemClock.uptimeMillis()
} catch (_: Throwable) {
    System.currentTimeMillis()
}

/**
 * Central orchestrator connecting SkyTap's pure-Kotlin AgentLoop with Android's
 * AccessibilityService, MediaProjection, VoiceManager, FloatingCompanionService,
 * and Compose UI.
 */
class SkyTapController(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val keyStore = SecureKeyStore(context)
    val configStore = ConfigStore(context)
    val historyStore = LocalRunHistoryStore(context)
    val voiceManager = VoiceManager(context)

    private val providerFactory = ProviderFactory(keyLookup = keyStore)

    private val _uiState = MutableStateFlow(
        SkyTapUiState(
            config = configStore.load(),
            recentHistory = emptyList()
        )
    )
    val uiState: StateFlow<SkyTapUiState> = _uiState.asStateFlow()

    private var activeRunJob: Job? = null
    private val activeRunId = AtomicLong(0L)
    @Volatile
    private var activeRunConfig: SkyTapConfig? = null
    @Volatile
    private var latestConfirmTarget: ConfirmTarget? = null
    @Volatile
    private var preActionUiChangeSeq: Long = 0L
    @Volatile
    private var captureWasActive: Boolean = false
    private var attachedCanvasRef: WeakReference<OverlayCanvasView> = WeakReference(null)

    private val sessionHistoryLock = Any()
    private val sessionHistory = mutableListOf<SessionHistoryEntry>()

    private val observer = object : ScreenObserver {
        override suspend fun captureFrame(includeImage: Boolean): ScreenFrame =
            withContext(Dispatchers.Default) {
                val (w, h) = screenDimensions()
                val ax = SkyTapAccessibilityService.current()
                val cfg = activeRunConfig ?: _uiState.value.config
                preActionUiChangeSeq = SkyTapAccessibilityService.currentUiChangeSeq()

                // When Accessibility isn't connected and user is testing Dry-run / Demo, supply a rich simulated phone screen
                if (ax == null) {
                    return@withContext if (cfg.mode == AgentMode.DRY_RUN || cfg.providerVendor == ProviderVendor.DEMO) {
                        simulatedPhoneFrame(w, h)
                    } else {
                        val captured = if (includeImage) {
                            ScreenCaptureService.current()?.captureJpegFrame()
                        } else {
                            null
                        }
                        ScreenFrame(
                            width = w,
                            height = h,
                            jpegBase64 = captured?.base64,
                            packageName = context.packageName,
                            appLabel = "SkyTap (Accessibility off)",
                            elements = emptyList(),
                            imageWidth = captured?.width ?: w,
                            imageHeight = captured?.height ?: h
                        )
                    }
                }

                val baseFrame = ax.snapshotUiTree(
                    screenWidth = w,
                    screenHeight = h,
                    protectPasswordManagers = cfg.hidePasswordManagers
                )
                FloatingCompanionService.current()?.canvas()?.setPasswordBounds(baseFrame.passwordBounds)

                val blockForPasswordMgr = cfg.hidePasswordManagers && baseFrame.isPasswordManagerForeground
                val captured = if (includeImage && !blockForPasswordMgr) {
                    ScreenCaptureService.current()?.captureJpegFrame(
                        passwordBounds = baseFrame.passwordBounds,
                        isPasswordManagerForeground = blockForPasswordMgr
                    )
                } else {
                    null
                }
                baseFrame.copy(
                    jpegBase64 = captured?.base64,
                    imageWidth = captured?.width ?: baseFrame.width,
                    imageHeight = captured?.height ?: baseFrame.height
                )
            }

        override suspend fun awaitUiSettle(afterTimestampMs: Long, timeoutMs: Long): Boolean {
            val cfg = activeRunConfig ?: _uiState.value.config
            val quietWindowMs = quietWindowForPace(cfg.actionPace)

            if (SkyTapAccessibilityService.current() == null) {
                delay(quietWindowMs)
                return true
            }

            val baselineSeq = preActionUiChangeSeq
            val clampedTimeout = timeoutMs.coerceIn(200L, 4_000L)
            val startMs = safeUptimeMillis()
            var lastSeenSeq = SkyTapAccessibilityService.currentUiChangeSeq()
            var changed = lastSeenSeq != baselineSeq
            var lastChangeAtMs = if (changed) startMs else 0L

            while (true) {
                val now = safeUptimeMillis()
                val currentSeq = SkyTapAccessibilityService.currentUiChangeSeq()
                if (currentSeq != lastSeenSeq) {
                    lastSeenSeq = currentSeq
                    changed = true
                    lastChangeAtMs = now
                }
                if (changed && (now - lastChangeAtMs) >= quietWindowMs) {
                    return true
                }
                if ((now - startMs) >= clampedTimeout) {
                    return changed
                }
                delay(UI_SETTLE_POLL_MS)
            }
        }
    }

    private val executor = object : ActionExecutor {
        override suspend fun execute(
            command: MobileCommand,
            frame: ScreenFrame,
            mode: AgentMode
        ): ExecutionResult {
            renderOverlayCue(command, frame, mode)

            if (mode == AgentMode.DRY_RUN) {
                return ExecutionResult(
                    ok = true,
                    message = "Dry-run preview: ${command.redactedSummary(frame.elements)}",
                    dryRunSimulated = true
                )
            }

            if (mode == AgentMode.GUIDE) {
                return if (command.isGuideAllowed) {
                    ExecutionResult(true, "Guide cue drawn")
                } else {
                    ExecutionResult(false, "Blocked acting command in Guide mode")
                }
            }

            val ax = SkyTapAccessibilityService.current()
                ?: return ExecutionResult(
                    ok = false,
                    message = "Enable SkyTap Accessibility Service in Settings to perform live actions."
                )

            if (command.isMutating) {
                preActionUiChangeSeq = SkyTapAccessibilityService.currentUiChangeSeq()
            }

            return withContext(Dispatchers.IO) {
                ax.executeCommand(command, frame, mode)
            }
        }
    }

    private val confirmationHandler = object : ConfirmationHandler {
        override suspend fun requestConfirmation(
            summary: String,
            reason: String,
            alwaysAsk: Boolean,
            timeoutMs: Long
        ): Boolean {
            val deferred = CompletableDeferred<Boolean>()
            val timeoutSec = (timeoutMs / 1_000L).toInt().coerceAtLeast(1)
            val pending = PendingConfirmation(
                summary = summary,
                reason = reason,
                alwaysAsk = alwaysAsk,
                timeoutMs = timeoutMs,
                deferred = deferred,
                target = latestConfirmTarget,
                timeoutSec = timeoutSec,
                shownAtMs = safeUptimeMillis()
            )
            _uiState.update { it.copy(pendingConfirmation = pending) }
            return try {
                deferred.await()
            } finally {
                _uiState.update { state ->
                    if (state.pendingConfirmation === pending) {
                        state.copy(pendingConfirmation = null)
                    } else {
                        state
                    }
                }
            }
        }
    }

    private val agentLoop = AgentLoop(
        observer = observer,
        executor = executor,
        confirmHandler = confirmationHandler,
        providerFactory = providerFactory,
        logSink = historyStore
    )

    init {
        applyRuntimeSettings(_uiState.value.config)
        scope.launch(Dispatchers.IO) {
            val history = historyStore.recent()
            _uiState.update { it.copy(recentHistory = history) }
        }
        refreshReadiness()
        scope.launch {
            SkyTapAccessibilityService.isConnected.collect { refreshReadiness() }
        }
        scope.launch {
            ScreenCaptureService.isCapturing.collect { capturing ->
                val stopped = captureWasActive && !capturing
                captureWasActive = capturing
                if (capturing) {
                    _uiState.update { it.copy(visionHintBanner = null) }
                } else if (stopped) {
                    notifyScreenCaptureStopped()
                }
                refreshReadiness()
            }
        }
        scope.launch {
            FloatingCompanionService.isRunning.collect { running ->
                if (running) {
                    attachOverlayCanvas(FloatingCompanionService.current()?.canvas(), _uiState.value.config)
                } else {
                    detachOverlayCanvas()
                }
                refreshReadiness()
            }
        }
        scope.launch {
            voiceManager.isListening.collect { listening ->
                _uiState.update { state ->
                    state.copy(
                        isListening = listening,
                        companionState = if (listening) CompanionState.LISTENING
                        else if (state.companionState == CompanionState.LISTENING) CompanionState.IDLE
                        else state.companionState
                    )
                }
            }
        }
        scope.launch {
            voiceManager.partialTranscript.collect { text ->
                _uiState.update { it.copy(liveTranscript = text) }
            }
        }
    }

    fun isRunning(): Boolean = activeRunJob?.isActive == true

    /**
     * Returns true when SkyTap is actively running, listening to voice, showing Guide cues,
     * or waiting on a confirmation prompt — used by the hardware kill switch.
     */
    fun isActiveOrListening(): Boolean {
        val state = _uiState.value
        return isRunning() ||
            voiceManager.isListening.value ||
            state.isListening ||
            state.companionState == CompanionState.GUIDING ||
            state.companionState == CompanionState.LISTENING ||
            state.pendingConfirmation != null
    }

    fun refreshReadiness() {
        scope.launch(Dispatchers.IO) {
            val cfg = _uiState.value.config
            val savedVendors = ProviderVendor.entries.filter { keyStore.hasApiKey(it) }.toSet()
            val keyOk = !cfg.providerVendor.requiresKey || cfg.providerVendor in savedVendors
            val micGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            val overlayGranted = runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
            val captureActive = ScreenCaptureService.isCapturing.value

            _uiState.update {
                it.copy(
                    savedKeyVendors = savedVendors,
                    visionHintBanner = if (captureActive) null else it.visionHintBanner,
                    readiness = ReadinessStatus(
                        accessibilityEnabled = SkyTapAccessibilityService.isConnected.value,
                        overlayPermissionGranted = overlayGranted,
                        microphoneGranted = micGranted,
                        screenCaptureActive = captureActive,
                        overlayActive = FloatingCompanionService.isRunning.value,
                        providerKeyReady = keyOk
                    )
                )
            }
        }
    }

    fun updateConfig(transform: (SkyTapConfig) -> SkyTapConfig) {
        var previousMode: AgentMode? = null
        var nextConfig: SkyTapConfig? = null
        _uiState.update { state ->
            previousMode = state.config.mode
            val next = transform(state.config)
            nextConfig = next
            state.copy(config = next)
        }
        val toSave = nextConfig ?: return
        if (previousMode != null && previousMode != toSave.mode) {
            clearSessionHistory()
        }
        applyRuntimeSettings(toSave)
        scope.launch(Dispatchers.IO) {
            configStore.save(toSave)
            refreshReadiness()
        }
    }

    fun saveApiKey(vendor: ProviderVendor, key: String) {
        scope.launch(Dispatchers.IO) {
            val result = keyStore.saveApiKey(vendor, key)
            if (result.isFailure) {
                _uiState.update {
                    it.copy(
                        companionState = CompanionState.ERROR,
                        statusDetail = "Could not securely store API key in AndroidKeyStore."
                    )
                }
            }
            refreshReadiness()
        }
    }

    fun addAppNote(packageName: String, note: String) {
        val pkg = packageName.trim()
        val cleaned = note.trim()
        if (pkg.isEmpty() || cleaned.isEmpty()) return
        updateConfig { cfg ->
            cfg.copy(appNotes = addAppNoteToMap(cfg.appNotes, pkg, cleaned))
        }
    }

    fun removeAppNotes(packageName: String) {
        updateConfig { cfg ->
            val next = cfg.appNotes.toMutableMap()
            next.remove(packageName)
            cfg.copy(appNotes = next)
        }
    }

    fun clearHistory() {
        clearSessionHistory()
        _uiState.update { it.copy(recentHistory = emptyList(), currentRunSteps = emptyList()) }
        scope.launch(Dispatchers.IO) {
            historyStore.clear()
        }
    }

    fun clearSessionHistory() {
        synchronized(sessionHistoryLock) {
            sessionHistory.clear()
        }
        _uiState.update { it.copy(sessionHistoryCount = 0) }
    }

    fun dismissAnswerCard() {
        _uiState.update { it.copy(answerCard = null) }
    }

    fun dismissVisionHint() {
        _uiState.update { it.copy(visionHintBanner = null) }
    }

    fun clearGuideMarks() {
        FloatingCompanionService.current()?.canvas()?.clearGuideMarks()
        _uiState.update { it.copy(hasGuideMarks = false) }
    }

    /**
     * Routes answer insertion through [submitCommand] and [AgentLoop]/[SafetyGate]
     * so password fields, Guide mode, Dry-run mode, and confirmation rules are never bypassed.
     */
    fun insertAnswerText(text: String) {
        val cleaned = cleanMarkdownForInsertion(text)
        if (cleaned.isEmpty()) return
        val escaped = cleaned.replace("\\", "\\\\").replace("\"", "\\\"")
        submitCommand("type \"$escaped\"")
    }

    suspend fun testProviderConnection(
        config: SkyTapConfig,
        apiKeyOverride: String? = null
    ): Result<String> = providerFactory.ping(config, apiKeyOverride.orEmpty())

    suspend fun fetchAvailableModels(
        config: SkyTapConfig,
        apiKeyOverride: String? = null
    ): Result<List<String>> = providerFactory.listModels(config, apiKeyOverride.orEmpty())

    /**
     * Transitions from DRY_RUN to ASSIST when onboarding is complete, Accessibility is enabled,
     * and a live non-DEMO provider is ready. Returns true if mode switched to ASSIST.
     */
    fun recommendAssistIfReady(): Boolean {
        val state = _uiState.value
        val ready = state.config.mode == AgentMode.DRY_RUN &&
            state.config.onboardingComplete &&
            state.config.providerVendor != ProviderVendor.DEMO &&
            state.readiness.accessibilityEnabled &&
            state.readiness.providerKeyReady
        if (!ready) return false
        updateConfig { it.copy(mode = AgentMode.ASSIST) }
        return true
    }

    suspend fun installedLaunchableApps(): List<InstalledAppInfo> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching {
            pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        }.getOrDefault(emptyList())
        val ownPkg = context.packageName
        resolved
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName?.trim().orEmpty()
                if (pkg.isEmpty() || pkg == ownPkg) return@mapNotNull null
                val label = runCatching { info.loadLabel(pm)?.toString().orEmpty().trim() }
                    .getOrDefault("")
                    .ifBlank { pkg }
                InstalledAppInfo(packageName = pkg, label = label)
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase(Locale.ROOT) }
    }

    fun speakTestReply() {
        val cfg = _uiState.value.config
        voiceManager.setSpeechRate(cfg.ttsSpeechRate)
        voiceManager.setVoiceName(cfg.ttsVoiceName)
        voiceManager.speakTestReply()
    }

    fun availableLocalVoices(): List<String> = voiceManager.availableLocalVoices()

    fun updateOrbPosition(edge: String, yFraction: Float) {
        val normalizedEdge = if (edge.trim().equals("right", ignoreCase = true)) "right" else "left"
        val clampedY = yFraction.coerceIn(0.05f, 0.92f)
        updateConfig { it.copy(orbEdge = normalizedEdge, orbYFraction = clampedY) }
    }

    fun resetOnboarding() {
        updateConfig { it.copy(onboardingComplete = false) }
    }

    fun replayInDryRun(goal: String) {
        val trimmed = goal.trim()
        if (trimmed.isEmpty()) return
        submitCommand(trimmed, overrideMode = AgentMode.DRY_RUN)
    }

    fun buildRedactedDiagnosticReport(): String {
        val state = _uiState.value
        val androidRelease = Build.VERSION.RELEASE ?: "unknown"
        return formatRedactedDiagnosticReport(
            apiLevel = Build.VERSION.SDK_INT,
            androidRelease = androidRelease,
            appVersionName = BuildConfig.VERSION_NAME,
            appVersionCode = BuildConfig.VERSION_CODE,
            config = state.config,
            readiness = state.readiness,
            savedKeyVendorCount = state.savedKeyVendors.size
        )
    }

    fun notifyScreenCaptureStopped() {
        _uiState.update { state ->
            state.copy(
                statusDetail = SCREEN_VISION_PAUSED_MESSAGE,
                readiness = state.readiness.copy(screenCaptureActive = false)
            )
        }
    }

    fun toggleVoiceFromOverlay() {
        if (voiceManager.isListening.value) {
            voiceManager.stopListening()
            return
        }
        if (isRunning()) {
            emergencyStop("Interrupted by voice button")
        }
        startVoiceCommand()
    }

    fun startVoiceCommand() {
        val micGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!micGranted) {
            _uiState.update {
                it.copy(
                    companionState = CompanionState.ERROR,
                    statusDetail = "Grant Microphone permission to use Push-to-Talk."
                )
            }
            return
        }

        val lang = _uiState.value.config.sttLanguage
        voiceManager.startListening(
            languageTag = lang,
            onPartial = { partial ->
                _uiState.update { it.copy(liveTranscript = partial, statusDetail = "Hearing: $partial") }
            },
            onFinal = { finalText ->
                _uiState.update { it.copy(liveTranscript = finalText) }
                submitCommand(finalText)
            },
            onError = { err ->
                _uiState.update { it.copy(companionState = CompanionState.ERROR, statusDetail = err) }
            }
        )
    }

    fun submitCommand(rawText: String, overrideMode: AgentMode? = null) {
        val text = rawText.trim()
        if (text.isEmpty()) return

        val runId = activeRunId.incrementAndGet()
        _uiState.value.pendingConfirmation?.resolve(false)
        latestConfirmTarget = null
        FloatingCompanionService.current()?.canvas()?.clearConfirmPreview()
        activeRunJob?.cancel()
        voiceManager.stopSpeaking()

        val cfg = _uiState.value.config.let { c ->
            if (overrideMode != null) c.copy(mode = overrideMode) else c
        }
        activeRunConfig = cfg
        applyRuntimeSettings(cfg)

        val showVisionHint = cfg.providerVendor != ProviderVendor.DEMO &&
            !ScreenCaptureService.isCapturing.value
        val displayGoal = redactGoalForSessionHistory(text)
        val historySnapshot = snapshotSessionHistory(cfg.mode)
        val spokeInRun = AtomicBoolean(false)
        val lastSpokenSayText = AtomicReference<String?>(null)

        _uiState.update {
            it.copy(
                isRunning = true,
                runStartedAtMs = System.currentTimeMillis(),
                pendingConfirmation = null,
                confirmTarget = null,
                answerCard = null,
                currentRunSteps = emptyList(),
                latestReply = "",
                statusDetail = "Starting: $displayGoal",
                visionHintBanner = if (showVisionHint) VISION_HINT_BANNER_TEXT else null
            )
        }

        var launchedJob: Job? = null
        launchedJob = scope.launch(Dispatchers.Default) {
            try {
                agentLoop.run(text, cfg, sessionHistory = historySnapshot) { event ->
                    if (activeRunId.get() != runId) return@run
                    when (event) {
                        is AgentEvent.StateChanged -> {
                            _uiState.update {
                                it.copy(companionState = event.state, statusDetail = event.detail)
                            }
                        }
                        is AgentEvent.ConfirmTargetPreview -> {
                            val target = event.target
                            latestConfirmTarget = target
                            _uiState.update { it.copy(confirmTarget = target) }
                            val canvas = FloatingCompanionService.current()?.canvas()
                            if (target != null) {
                                canvas?.showConfirmPreview(
                                    bounds = target.bounds,
                                    pointX = target.pointX,
                                    pointY = target.pointY,
                                    label = target.label
                                )
                            } else {
                                canvas?.clearConfirmPreview()
                            }
                        }
                        is AgentEvent.SayReply -> {
                            _uiState.update { it.copy(latestReply = event.text) }
                            val spoken = event.text.trim()
                            if (cfg.speakReplies && spoken.isNotEmpty()) {
                                spokeInRun.set(true)
                                lastSpokenSayText.set(spoken)
                                voiceManager.speak(spoken)
                            }
                        }
                        is AgentEvent.AnswerCard -> {
                            _uiState.update {
                                it.copy(
                                    answerCard = AnswerCardState(markdown = event.markdown, isError = false),
                                    latestReply = event.markdown
                                )
                            }
                            if (cfg.speakReplies && event.markdown.isNotBlank()) {
                                val summary = summarizeForTts(event.markdown)
                                if (summary.isNotEmpty()) {
                                    spokeInRun.set(true)
                                    voiceManager.speak(summary)
                                }
                            }
                        }
                        is AgentEvent.Asked -> {
                            val count = recordSessionHistory(
                                goal = text,
                                outcome = "Asked: ${event.question}",
                                mode = cfg.mode
                            )
                            _uiState.update {
                                it.copy(
                                    isRunning = false,
                                    runStartedAtMs = null,
                                    companionState = CompanionState.PAUSED,
                                    statusDetail = "Waiting for your reply",
                                    latestReply = event.question,
                                    sessionHistoryCount = count
                                )
                            }
                            val question = event.question.trim()
                            val alreadySpoken = spokeInRun.get() && lastSpokenSayText.get() == question
                            if (cfg.speakReplies && question.isNotEmpty() && !alreadySpoken) {
                                spokeInRun.set(true)
                                lastSpokenSayText.set(question)
                                val onDone: (() -> Unit)? = if (cfg.autoListenOnAsk) {
                                    {
                                        if (activeRunId.get() == runId && !_uiState.value.isRunning) {
                                            startVoiceCommand()
                                        }
                                    }
                                } else {
                                    null
                                }
                                voiceManager.speak(question, onFinished = onDone)
                            } else if (cfg.autoListenOnAsk) {
                                // Dispatch on Main (non-immediate) so any pending SayReply speak()
                                // queued on mainHandler updates voiceManager.isSpeaking first.
                                scope.launch(Dispatchers.Main) {
                                    if (alreadySpoken) {
                                        voiceManager.isSpeaking.first { speaking -> !speaking }
                                    }
                                    if (activeRunId.get() == runId && !_uiState.value.isRunning) {
                                        startVoiceCommand()
                                    }
                                }
                            }
                        }
                        is AgentEvent.StepRecorded -> {
                            _uiState.update {
                                it.copy(
                                    currentRunSteps = it.currentRunSteps + event.step,
                                    recentHistory = listOf(event.step) + it.recentHistory.take(79)
                                )
                            }
                        }
                        is AgentEvent.Completed -> {
                            val count = recordSessionHistory(
                                goal = text,
                                outcome = event.summary,
                                mode = cfg.mode
                            )
                            _uiState.update {
                                it.copy(
                                    isRunning = false,
                                    runStartedAtMs = null,
                                    companionState = CompanionState.DONE,
                                    latestReply = event.summary,
                                    statusDetail = event.summary,
                                    sessionHistoryCount = count
                                )
                            }
                            if (cfg.speakReplies && event.summary.isNotBlank() && !spokeInRun.get()) {
                                spokeInRun.set(true)
                                voiceManager.speak(event.summary)
                            }
                        }
                        is AgentEvent.Failed -> {
                            val count = recordSessionHistory(
                                goal = text,
                                outcome = "Stopped: ${event.reason}",
                                mode = cfg.mode
                            )
                            _uiState.update {
                                it.copy(
                                    isRunning = false,
                                    runStartedAtMs = null,
                                    companionState = CompanionState.ERROR,
                                    latestReply = event.reason,
                                    statusDetail = event.reason,
                                    answerCard = AnswerCardState(markdown = event.reason, isError = true),
                                    sessionHistoryCount = count
                                )
                            }
                        }
                    }
                }
            } finally {
                if (activeRunId.get() == runId && activeRunJob === launchedJob) {
                    activeRunConfig = null
                    latestConfirmTarget = null
                    FloatingCompanionService.current()?.canvas()?.clearConfirmPreview()
                    _uiState.update {
                        it.copy(
                            isRunning = false,
                            runStartedAtMs = null,
                            pendingConfirmation = null,
                            confirmTarget = null
                        )
                    }
                }
            }
        }
        activeRunJob = launchedJob
    }

    fun emergencyStop(reason: String = "Stopped by user") {
        activeRunId.incrementAndGet()
        activeRunConfig = null
        latestConfirmTarget = null
        _uiState.value.pendingConfirmation?.resolve(false)
        activeRunJob?.cancel()
        activeRunJob = null
        voiceManager.cancelListening()
        voiceManager.stopSpeaking()
        FloatingCompanionService.current()?.canvas()?.clearAll()
        _uiState.update {
            it.copy(
                isRunning = false,
                isListening = false,
                runStartedAtMs = null,
                pendingConfirmation = null,
                confirmTarget = null,
                hasGuideMarks = false,
                companionState = CompanionState.PAUSED,
                statusDetail = reason
            )
        }
    }

    private fun applyRuntimeSettings(cfg: SkyTapConfig) {
        voiceManager.setSpeechRate(cfg.ttsSpeechRate)
        voiceManager.setVoiceName(cfg.ttsVoiceName)
        applyOverlaySettings(cfg)
    }

    private fun applyOverlaySettings(cfg: SkyTapConfig) {
        attachOverlayCanvas(FloatingCompanionService.current()?.canvas(), cfg)
    }

    private fun attachOverlayCanvas(canvas: OverlayCanvasView?, cfg: SkyTapConfig) {
        val previous = attachedCanvasRef.get()
        if (previous != null && previous !== canvas) {
            previous.onGuideMarksChanged = null
        }
        if (canvas == null) {
            attachedCanvasRef = WeakReference(null)
            return
        }
        attachedCanvasRef = WeakReference(canvas)
        canvas.animationSpeed = cfg.animationSpeed
        canvas.setShowGuideDrawings(cfg.showGuideDrawings)
        canvas.onGuideMarksChanged = { has ->
            _uiState.update { it.copy(hasGuideMarks = has) }
        }
        _uiState.update { it.copy(hasGuideMarks = canvas.hasGuideMarks()) }
    }

    private fun detachOverlayCanvas() {
        attachedCanvasRef.get()?.onGuideMarksChanged = null
        attachedCanvasRef = WeakReference(null)
        _uiState.update { it.copy(hasGuideMarks = false) }
    }

    private fun snapshotSessionHistory(mode: AgentMode): List<SessionHistoryEntry> {
        val nowMs = System.currentTimeMillis()
        synchronized(sessionHistoryLock) {
            val pruned = pruneSessionHistory(sessionHistory, mode, nowMs)
            sessionHistory.clear()
            sessionHistory.addAll(pruned)
            return pruned
        }
    }

    private fun recordSessionHistory(goal: String, outcome: String, mode: AgentMode): Int {
        val nowMs = System.currentTimeMillis()
        val entry = SessionHistoryEntry(
            goal = redactGoalForSessionHistory(goal),
            outcome = Redactor.redactFreeText(outcome).trim().take(240),
            mode = mode,
            timestampMs = nowMs
        )
        synchronized(sessionHistoryLock) {
            val pruned = pruneSessionHistory(sessionHistory + entry, mode, nowMs)
            sessionHistory.clear()
            sessionHistory.addAll(pruned)
            return sessionHistory.size
        }
    }

    private fun renderOverlayCue(command: MobileCommand, frame: ScreenFrame, mode: AgentMode) {
        val canvas = FloatingCompanionService.current()?.canvas() ?: return
        val cfg = activeRunConfig ?: _uiState.value.config
        attachOverlayCanvas(canvas, cfg)
        canvas.setPasswordBounds(frame.passwordBounds)
        val dryRun = (mode == AgentMode.DRY_RUN)
        when (command) {
            is MobileCommand.Tap ->
                canvas.showTapFlight(command.x, command.y, if (dryRun) "Dry-run tap" else "Tap", dryRun)
            is MobileCommand.DoubleTap ->
                canvas.showTapFlight(command.x, command.y, "Double tap", dryRun)
            is MobileCommand.LongPress ->
                canvas.showTapFlight(command.x, command.y, "Long press", dryRun)
            is MobileCommand.Swipe ->
                canvas.showSwipe(command.x1, command.y1, command.x2, command.y2, dryRun = dryRun)
            is MobileCommand.ElementPress -> frame.elementById(command.elementId)?.let { el ->
                canvas.showTapFlight(el.bounds.centerX, el.bounds.centerY, el.bestName().take(24), dryRun)
            }
            is MobileCommand.ElementDoubleTap -> frame.elementById(command.elementId)?.let { el ->
                val label = el.bestName().take(18).let { if (it.isBlank()) "Double tap" else "Double tap $it" }
                canvas.showTapFlight(el.bounds.centerX, el.bounds.centerY, label, dryRun)
            }
            is MobileCommand.ElementLongPress -> frame.elementById(command.elementId)?.let { el ->
                val label = el.bestName().take(18).let { if (it.isBlank()) "Long press" else "Long press $it" }
                canvas.showTapFlight(el.bounds.centerX, el.bounds.centerY, label, dryRun)
            }
            is MobileCommand.ElementType -> frame.elementById(command.elementId)?.let { el ->
                canvas.showTapFlight(el.bounds.centerX, el.bounds.centerY, "Type here", dryRun)
            }
            is MobileCommand.ElementFocus -> frame.elementById(command.elementId)?.let { el ->
                canvas.showTapFlight(el.bounds.centerX, el.bounds.centerY, "Focus", dryRun)
            }
            is MobileCommand.PointAt ->
                canvas.showPointer(command.x, command.y, command.label)
            is MobileCommand.ElementPoint -> frame.elementById(command.elementId)?.let { el ->
                canvas.showPointer(el.bounds.centerX, el.bounds.centerY, command.label.ifBlank { el.bestName() })
            }
            is MobileCommand.Circle ->
                canvas.showCircle(command.x, command.y, command.radius, command.label)
            is MobileCommand.ElementCircle -> frame.elementById(command.elementId)?.let { el ->
                val radius = (maxOf(el.bounds.width, el.bounds.height) / 2 + 12).coerceAtLeast(28)
                canvas.showCircle(el.bounds.centerX, el.bounds.centerY, radius, command.label.ifBlank { el.bestName() })
            }
            is MobileCommand.Highlight ->
                canvas.showHighlight(command.x, command.y, command.width, command.height, command.label)
            is MobileCommand.ElementHighlight -> frame.elementById(command.elementId)?.let { el ->
                canvas.showBox(el.bounds, command.label.ifBlank { el.bestName() })
            }
            is MobileCommand.ElementBox -> frame.elementById(command.elementId)?.let { el ->
                canvas.showBox(el.bounds, command.label.ifBlank { el.bestName() })
            }
            is MobileCommand.StepBadge ->
                canvas.showStepBadge(command.step, command.x, command.y, command.label)
            is MobileCommand.ElementStepBadge -> frame.elementById(command.elementId)?.let { el ->
                canvas.showStepBadge(command.step, el.bounds.centerX, el.bounds.centerY, command.label.ifBlank { el.bestName() })
            }
            is MobileCommand.Arrow ->
                canvas.showArrow(command.x1, command.y1, command.x2, command.y2)
            is MobileCommand.ClearOverlay -> canvas.clearAll()
            else -> Unit
        }
        _uiState.update { it.copy(hasGuideMarks = canvas.hasGuideMarks()) }
    }

    private fun screenDimensions(): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            return bounds.width().coerceAtLeast(320) to bounds.height().coerceAtLeast(320)
        }
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return dm.widthPixels.coerceAtLeast(320) to dm.heightPixels.coerceAtLeast(320)
    }

    private fun simulatedPhoneFrame(w: Int, h: Int): ScreenFrame = ScreenFrame(
        width = w,
        height = h,
        packageName = "com.skytap.demo.directory",
        appLabel = "Demo Phone Screen",
        simulated = true,
        elements = listOf(
            UiElement(
                id = 1,
                role = "textfield",
                hint = "Search contacts or apps",
                bounds = RectPx(72, 220, w - 72, 340),
                clickable = true,
                editable = true
            ),
            UiElement(
                id = 2,
                role = "button",
                text = "Search",
                bounds = RectPx(w - 280, 360, w - 72, 460),
                clickable = true
            ),
            UiElement(
                id = 3,
                role = "button",
                text = "Pay Now ₹499",
                bounds = RectPx(72, 540, w - 72, 660),
                clickable = true
            ),
            UiElement(
                id = 4,
                role = "button",
                text = "Send Message",
                bounds = RectPx(72, 700, w - 72, 820),
                clickable = true
            )
        )
    )

    companion object {
        const val MAX_APP_NOTE_PACKAGES = 10
        const val MAX_NOTES_PER_PACKAGE = 5
        const val MAX_SESSION_HISTORY = 6
        const val SESSION_HISTORY_TTL_MS = 30L * 60L * 1_000L
        const val VISION_HINT_BANNER_TEXT = "Screen Vision is off — enable it for full visual accuracy"
        const val SCREEN_VISION_PAUSED_MESSAGE = "Screen Vision paused — tap Vision chip to resume"
        private const val UI_SETTLE_POLL_MS = 40L

        private val TYPE_GOAL_PREFIX_REGEX = Regex(
            "^(?:please\\s+)?(?:type|dictate|enter|input|write)\\s+.+$",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        private val MARKDOWN_LINK_REGEX = Regex("\\[([^\\]]+)]\\([^)]*\\)")
        private val MARKDOWN_DECOR_REGEX = Regex("[`*_~#]+")
        private val WHITESPACE_REGEX = Regex("\\s+")

        internal fun quietWindowForPace(actionPace: String): Long = when (actionPace.trim().lowercase(Locale.ROOT)) {
            "careful" -> 320L
            "fast" -> 100L
            else -> 180L
        }

        internal fun pruneSessionHistory(
            entries: List<SessionHistoryEntry>,
            mode: AgentMode,
            nowMs: Long
        ): List<SessionHistoryEntry> = entries
            .filter { entry ->
                entry.mode == mode &&
                    (nowMs - entry.timestampMs) in 0L..SESSION_HISTORY_TTL_MS
            }
            .takeLast(MAX_SESSION_HISTORY)

        internal fun redactGoalForSessionHistory(goal: String): String {
            val trimmed = goal.trim()
            if (TYPE_GOAL_PREFIX_REGEX.matches(trimmed)) {
                return "type [redacted]"
            }
            return Redactor.redactFreeText(trimmed).take(200)
        }

        internal fun cleanMarkdownForInsertion(markdown: String): String {
            val withoutLinks = MARKDOWN_LINK_REGEX.replace(markdown, "$1")
            val withoutDecor = MARKDOWN_DECOR_REGEX.replace(withoutLinks, "")
            return WHITESPACE_REGEX.replace(withoutDecor, " ").trim()
        }

        internal fun summarizeForTts(markdown: String): String {
            val cleaned = cleanMarkdownForInsertion(markdown)
            if (cleaned.length <= 220) return cleaned
            val sentenceEnd = cleaned.indexOfAny(charArrayOf('.', '!', '?'), startIndex = 60)
            return if (sentenceEnd in 60..220) {
                cleaned.substring(0, sentenceEnd + 1)
            } else {
                cleaned.take(220).trimEnd()
            }
        }

        /**
         * Pure helper for generating a strictly redacted diagnostic report:
         * includes Android API level, app version, readiness booleans, mode, provider vendor/model,
         * and UI/pace settings — strictly ZERO API keys, ZERO app notes, and ZERO typed text.
         */
        internal fun formatRedactedDiagnosticReport(
            apiLevel: Int,
            androidRelease: String,
            appVersionName: String,
            appVersionCode: Int,
            config: SkyTapConfig,
            readiness: ReadinessStatus,
            savedKeyVendorCount: Int
        ): String = buildString {
            appendLine("SkyTap Diagnostic Report (Redacted)")
            appendLine("app_version: $appVersionName ($appVersionCode)")
            appendLine("android: API $apiLevel (Android $androidRelease)")
            appendLine("mode: ${config.mode.name}")
            appendLine("provider_vendor: ${config.providerVendor.id}")
            appendLine("provider_model: ${config.model.ifBlank { config.providerVendor.defaultModel }}")
            appendLine("saved_key_vendors_count: $savedKeyVendorCount")
            appendLine("confirmations_enabled: ${config.confirmationsEnabled}")
            appendLine("confirm_timeout_sec: ${config.confirmTimeoutSec}")
            appendLine("touch_mode_allowed: ${config.touchModeAllowed}")
            appendLine("hide_password_managers: ${config.hidePasswordManagers}")
            appendLine("private_mode_active: ${config.privateAppPackage.isNotBlank()}")
            appendLine("app_notes_packages_count: ${config.appNotes.size}")
            appendLine("readiness.accessibility: ${readiness.accessibilityEnabled}")
            appendLine("readiness.overlay_permission: ${readiness.overlayPermissionGranted}")
            appendLine("readiness.microphone: ${readiness.microphoneGranted}")
            appendLine("readiness.screen_capture: ${readiness.screenCaptureActive}")
            appendLine("readiness.overlay_active: ${readiness.overlayActive}")
            appendLine("readiness.provider_key_ready: ${readiness.providerKeyReady}")
            appendLine("animation_speed: ${config.animationSpeed}")
            appendLine("action_pace: ${config.actionPace}")
            appendLine("orb_size: ${config.orbSize}")
            appendLine("show_guide_drawings: ${config.showGuideDrawings}")
            appendLine("theme_mode: ${config.themeMode}")
            appendLine("tts_enabled: ${config.speakReplies}")
            appendLine("tts_speech_rate: ${config.ttsSpeechRate}")
            appendLine("auto_listen_on_ask: ${config.autoListenOnAsk}")
        }.trimEnd()

        /**
         * Pure helper for adding a per-app note while enforcing package and per-package caps.
         * Caps distinct packages at [maxPackages] without blocking additions to existing packages.
         */
        internal fun addAppNoteToMap(
            existing: Map<String, List<String>>,
            packageName: String,
            note: String,
            maxPackages: Int = MAX_APP_NOTE_PACKAGES,
            maxNotesPerPackage: Int = MAX_NOTES_PER_PACKAGE
        ): Map<String, List<String>> {
            val pkg = packageName.trim()
            val cleaned = note.trim()
            if (pkg.isEmpty() || cleaned.isEmpty()) return existing
            val isExistingPkg = pkg in existing
            if (!isExistingPkg && existing.size >= maxPackages) return existing
            val currentList = existing[pkg].orEmpty()
            if (currentList.size >= maxNotesPerPackage) return existing
            val next = existing.toMutableMap()
            next[pkg] = currentList + cleaned
            return next
        }
    }
}
