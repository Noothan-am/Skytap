package com.skytap.mobile.controller

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.content.ContextCompat
import com.skytap.core.agent.ActionExecutor
import com.skytap.core.agent.AgentEvent
import com.skytap.core.agent.AgentLoop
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
import com.skytap.core.model.SkyTapConfig
import com.skytap.core.model.UiElement
import com.skytap.core.providers.ProviderFactory
import com.skytap.mobile.data.ConfigStore
import com.skytap.mobile.data.LocalRunHistoryStore
import com.skytap.mobile.data.SecureKeyStore
import com.skytap.mobile.overlay.FloatingCompanionService
import com.skytap.mobile.overlay.OverlayAnnotation
import com.skytap.mobile.service.ScreenCaptureService
import com.skytap.mobile.service.SkyTapAccessibilityService
import com.skytap.mobile.voice.VoiceManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

data class PendingConfirmation(
    val summary: String,
    val reason: String,
    val alwaysAsk: Boolean,
    val timeoutMs: Long,
    private val deferred: CompletableDeferred<Boolean>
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
    val savedKeyVendors: Set<ProviderVendor> = emptySet()
)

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

    private val observer = object : ScreenObserver {
        override suspend fun captureFrame(includeImage: Boolean): ScreenFrame =
            withContext(Dispatchers.Default) {
                val (w, h) = screenDimensions()
                val ax = SkyTapAccessibilityService.current()
                val cfg = activeRunConfig ?: _uiState.value.config

                // When Accessibility isn't connected and user is testing Dry-run / Demo, supply a rich simulated phone screen
                if (ax == null) {
                    return@withContext if (cfg.mode == AgentMode.DRY_RUN || cfg.providerVendor == ProviderVendor.DEMO) {
                        simulatedPhoneFrame(w, h)
                    } else {
                        ScreenFrame(
                            width = w,
                            height = h,
                            packageName = context.packageName,
                            appLabel = "SkyTap (Accessibility off)",
                            elements = emptyList()
                        )
                    }
                }

                val baseFrame = ax.snapshotUiTree(
                    screenWidth = w,
                    screenHeight = h,
                    protectPasswordManagers = cfg.hidePasswordManagers
                )
                val blockForPasswordMgr = cfg.hidePasswordManagers && baseFrame.isPasswordManagerForeground
                val jpeg = if (includeImage && !blockForPasswordMgr) {
                    ScreenCaptureService.current()?.captureJpegBase64(
                        passwordBounds = baseFrame.passwordBounds,
                        isPasswordManagerForeground = blockForPasswordMgr
                    )
                } else {
                    null
                }
                baseFrame.copy(jpegBase64 = jpeg)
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
            val pending = PendingConfirmation(summary, reason, alwaysAsk, timeoutMs, deferred)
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
        scope.launch(Dispatchers.IO) {
            val history = historyStore.recent()
            _uiState.update { it.copy(recentHistory = history) }
        }
        refreshReadiness()
        scope.launch {
            SkyTapAccessibilityService.isConnected.collect { refreshReadiness() }
        }
        scope.launch {
            ScreenCaptureService.isCapturing.collect { refreshReadiness() }
        }
        scope.launch {
            FloatingCompanionService.isRunning.collect { refreshReadiness() }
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

            _uiState.update {
                it.copy(
                    savedKeyVendors = savedVendors,
                    readiness = ReadinessStatus(
                        accessibilityEnabled = SkyTapAccessibilityService.isConnected.value,
                        overlayPermissionGranted = overlayGranted,
                        microphoneGranted = micGranted,
                        screenCaptureActive = ScreenCaptureService.isCapturing.value,
                        overlayActive = FloatingCompanionService.isRunning.value,
                        providerKeyReady = keyOk
                    )
                )
            }
        }
    }

    fun updateConfig(transform: (SkyTapConfig) -> SkyTapConfig) {
        var nextConfig: SkyTapConfig? = null
        _uiState.update { state ->
            val next = transform(state.config)
            nextConfig = next
            state.copy(config = next)
        }
        val toSave = nextConfig ?: return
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
        _uiState.update { it.copy(recentHistory = emptyList(), currentRunSteps = emptyList()) }
        scope.launch(Dispatchers.IO) {
            historyStore.clear()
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
        activeRunJob?.cancel()
        voiceManager.stopSpeaking()

        val cfg = _uiState.value.config.let { c ->
            if (overrideMode != null) c.copy(mode = overrideMode) else c
        }
        activeRunConfig = cfg

        _uiState.update {
            it.copy(
                isRunning = true,
                pendingConfirmation = null,
                currentRunSteps = emptyList(),
                latestReply = "",
                statusDetail = "Starting: $text"
            )
        }

        var launchedJob: Job? = null
        launchedJob = scope.launch(Dispatchers.Default) {
            try {
                agentLoop.run(text, cfg) { event ->
                    if (activeRunId.get() != runId) return@run
                    when (event) {
                        is AgentEvent.StateChanged -> {
                            _uiState.update {
                                it.copy(companionState = event.state, statusDetail = event.detail)
                            }
                        }
                        is AgentEvent.SayReply -> {
                            _uiState.update { it.copy(latestReply = event.text) }
                            if (cfg.speakReplies) {
                                voiceManager.speak(event.text)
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
                            _uiState.update {
                                it.copy(
                                    isRunning = false,
                                    companionState = CompanionState.DONE,
                                    latestReply = event.summary,
                                    statusDetail = event.summary
                                )
                            }
                            if (cfg.speakReplies && event.summary.isNotBlank()) {
                                voiceManager.speak(event.summary)
                            }
                        }
                        is AgentEvent.Failed -> {
                            _uiState.update {
                                it.copy(
                                    isRunning = false,
                                    companionState = CompanionState.ERROR,
                                    latestReply = event.reason,
                                    statusDetail = event.reason
                                )
                            }
                        }
                    }
                }
            } finally {
                if (activeRunId.get() == runId && activeRunJob === launchedJob) {
                    activeRunConfig = null
                    _uiState.update { it.copy(isRunning = false, pendingConfirmation = null) }
                }
            }
        }
        activeRunJob = launchedJob
    }

    fun emergencyStop(reason: String = "Stopped by user") {
        activeRunId.incrementAndGet()
        activeRunConfig = null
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
                pendingConfirmation = null,
                companionState = CompanionState.PAUSED,
                statusDetail = reason
            )
        }
    }

    private fun renderOverlayCue(command: MobileCommand, frame: ScreenFrame, mode: AgentMode) {
        val canvas = FloatingCompanionService.current()?.canvas() ?: return
        val dryRun = (mode == AgentMode.DRY_RUN)
        when (command) {
            is MobileCommand.Tap ->
                canvas.showTransient(OverlayAnnotation.TapRipple(command.x.toFloat(), command.y.toFloat(), if (dryRun) "Dry-run tap" else "Tap", dryRun))
            is MobileCommand.DoubleTap ->
                canvas.showTransient(OverlayAnnotation.TapRipple(command.x.toFloat(), command.y.toFloat(), "Double tap", dryRun))
            is MobileCommand.LongPress ->
                canvas.showTransient(OverlayAnnotation.TapRipple(command.x.toFloat(), command.y.toFloat(), "Long press", dryRun))
            is MobileCommand.Swipe ->
                canvas.showTransient(OverlayAnnotation.SwipeArrow(command.x1.toFloat(), command.y1.toFloat(), command.x2.toFloat(), command.y2.toFloat()))
            is MobileCommand.ElementPress -> frame.elementById(command.elementId)?.let { el ->
                canvas.showTransient(OverlayAnnotation.TapRipple(el.bounds.centerX.toFloat(), el.bounds.centerY.toFloat(), el.bestName().take(24), dryRun))
            }
            is MobileCommand.ElementType -> frame.elementById(command.elementId)?.let { el ->
                canvas.showTransient(OverlayAnnotation.TapRipple(el.bounds.centerX.toFloat(), el.bounds.centerY.toFloat(), "Type here", dryRun))
            }
            is MobileCommand.PointAt ->
                canvas.addPersistentGuide(OverlayAnnotation.GuidePointer(command.x.toFloat(), command.y.toFloat(), command.label))
            is MobileCommand.ElementPoint -> frame.elementById(command.elementId)?.let { el ->
                canvas.addPersistentGuide(OverlayAnnotation.GuidePointer(el.bounds.centerX.toFloat(), el.bounds.centerY.toFloat(), command.label.ifBlank { el.bestName() }))
            }
            is MobileCommand.Circle ->
                canvas.addPersistentGuide(OverlayAnnotation.GuideCircle(command.x.toFloat(), command.y.toFloat(), command.radius.toFloat()))
            is MobileCommand.Highlight ->
                canvas.addPersistentGuide(OverlayAnnotation.GuideHighlight(command.x.toFloat(), command.y.toFloat(), command.width.toFloat(), command.height.toFloat()))
            is MobileCommand.Arrow ->
                canvas.addPersistentGuide(OverlayAnnotation.SwipeArrow(command.x1.toFloat(), command.y1.toFloat(), command.x2.toFloat(), command.y2.toFloat()))
            is MobileCommand.ClearOverlay -> canvas.clearAll()
            else -> Unit
        }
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

