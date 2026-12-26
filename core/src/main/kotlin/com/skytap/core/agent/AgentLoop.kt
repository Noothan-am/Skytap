package com.skytap.core.agent

import com.skytap.core.commands.MobileCommand
import com.skytap.core.commands.MobileNavAction
import com.skytap.core.commands.StreamingLineParser
import com.skytap.core.instant.InstantCommands
import com.skytap.core.model.ActionTiming
import com.skytap.core.model.AgentMode
import com.skytap.core.model.CompanionState
import com.skytap.core.model.RectPx
import com.skytap.core.model.RunStepLog
import com.skytap.core.model.ScreenFrame
import com.skytap.core.model.SessionHistoryEntry
import com.skytap.core.model.SkyTapConfig
import com.skytap.core.model.UiElement
import com.skytap.core.providers.PlannerRequest
import com.skytap.core.providers.ProviderException
import com.skytap.core.providers.ProviderFactory
import com.skytap.core.providers.StreamMeta
import com.skytap.core.providers.TurnHistoryEntry
import com.skytap.core.safety.PasswordManagers
import com.skytap.core.safety.Redactor
import com.skytap.core.safety.SafetyGate
import com.skytap.core.safety.SafetyVerdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

interface ScreenObserver {
    suspend fun captureFrame(includeImage: Boolean): ScreenFrame

    /**
     * Wait for the UI to settle after mutating commands.
     * Returns true when a UI change was detected (or assumed in default/test observers),
     * or false if no visible screen/accessibility change happened within [timeoutMs].
     */
    suspend fun awaitUiSettle(afterTimestampMs: Long, timeoutMs: Long = 1_200L): Boolean {
        val defaultDelay = when {
            timeoutMs <= 800L -> 120L
            timeoutMs >= 1_600L -> 450L
            else -> 260L
        }
        delay(defaultDelay)
        return true
    }
}

data class ExecutionResult(
    val ok: Boolean,
    val message: String,
    val dryRunSimulated: Boolean = false
)

interface ActionExecutor {
    suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode): ExecutionResult
}

interface ConfirmationHandler {
    /**
     * Ask user to approve a risky action. Must return false on timeout or cancellation.
     */
    suspend fun requestConfirmation(
        summary: String,
        reason: String,
        alwaysAsk: Boolean,
        timeoutMs: Long = 30_000L
    ): Boolean
}

interface RunLogSink {
    fun append(step: RunStepLog)
}

/**
 * Target geometry previewed on the overlay while the user decides on a confirmation prompt.
 */
data class ConfirmTarget(
    val bounds: RectPx? = null,
    val pointX: Int? = null,
    val pointY: Int? = null,
    val label: String = ""
)

sealed class AgentEvent {
    data class StateChanged(val state: CompanionState, val detail: String = "") : AgentEvent()
    data class SayReply(val text: String) : AgentEvent()
    data class AnswerCard(val markdown: String) : AgentEvent()
    data class ConfirmTargetPreview(val target: ConfirmTarget?) : AgentEvent()
    data class Asked(val question: String, val steps: List<RunStepLog>) : AgentEvent()
    data class StepRecorded(val step: RunStepLog) : AgentEvent()
    data class Completed(val summary: String, val steps: List<RunStepLog>) : AgentEvent()
    data class Failed(val reason: String, val steps: List<RunStepLog>) : AgentEvent()
}

/**
 * Core SkyTap mobile execution loop:
 * 1. Enforces privacy locks (Private App Mode, Password Manager blackout, Touch opt-in).
 * 2. Matches instant commands (<1 ms, zero model call).
 * 3. Streams model commands line-by-line via a non-blocking channel pipeline and executes as newlines arrive.
 * 4. Runs every command through SafetyGate + cross-turn duplicate-send guard; timeout/no-answer = deny.
 * 5. Feeds parse/execution errors back to the planner, detects truncation, repeats/stuck loops, `say`-only asks,
 *    and Guide single-turn completion.
 * 6. Records 6-clock timing telemetry with automatic typed-text redaction.
 */
class AgentLoop(
    private val observer: ScreenObserver,
    private val executor: ActionExecutor,
    private val confirmHandler: ConfirmationHandler,
    private val providerFactory: ProviderFactory,
    private val instantCommands: InstantCommands = InstantCommands(),
    private val logSink: RunLogSink? = null,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private sealed class StreamItem {
        data class Cmd(val command: MobileCommand, val parsedAtMs: Long) : StreamItem()
        data class ParseError(val error: String) : StreamItem()
    }

    suspend fun run(
        userGoal: String,
        config: SkyTapConfig,
        sessionHistory: List<SessionHistoryEntry> = emptyList(),
        onEvent: (AgentEvent) -> Unit = {}
    ): List<RunStepLog> {
        val steps = mutableListOf<RunStepLog>()
        val trimmedGoal = userGoal.trim()
        if (trimmedGoal.isEmpty()) {
            onEvent(AgentEvent.Failed("Empty command", steps))
            return steps
        }

        // Enforce Touch mode explicit opt-in
        val effectiveMode = if (config.mode == AgentMode.TOUCH && !config.touchModeAllowed) {
            onEvent(
                AgentEvent.Failed(
                    "Touch mode is disabled. Enable 'Allow Touch mode' in Settings -> Safety or switch to Assist / Dry-run.",
                    steps
                )
            )
            return steps
        } else {
            config.mode
        }

        val gate = SafetyGate(confirmationsEnabled = config.confirmationsEnabled)
        val confirmTimeoutMs = config.confirmTimeoutSec.coerceIn(3, 60) * 1_000L
        val effectiveMaxRunSec = if (config.runUntilDone && config.maxRunSeconds == 120) {
            600
        } else {
            config.maxRunSeconds
        }
        val maxRunMs = effectiveMaxRunSec.coerceIn(10, 3_600) * 1_000L
        val runStartMs = clockMs()
        val settleTimeoutMs = settleTimeoutForPace(config.actionPace)

        try {
            onEvent(AgentEvent.StateChanged(CompanionState.THINKING, "Reading screen..."))

            // 1. Instant command fast path (skip model call completely)
            val instantList = if (effectiveMode != AgentMode.GUIDE) {
                instantCommands.match(trimmedGoal)
            } else {
                null
            }
            if (instantList != null) {
                val obsStart = clockMs()
                val frame = observer.captureFrame(includeImage = false)
                val obsMs = (clockMs() - obsStart).coerceAtLeast(0)

                privacyBlockReason(frame, config)?.let { reason ->
                    onEvent(AgentEvent.StateChanged(CompanionState.PAUSED, reason))
                    onEvent(AgentEvent.Failed(reason, steps))
                    return steps
                }

                for (cmd in instantList) {
                    currentCoroutineContext().ensureActive()
                    val step = runCommand(
                        command = cmd,
                        frame = frame,
                        mode = effectiveMode,
                        gate = gate,
                        confirmTimeoutMs = confirmTimeoutMs,
                        forceAlwaysAskReason = null,
                        turn = 1,
                        source = "instant",
                        obsMs = obsMs,
                        netMs = 0,
                        infMs = 0,
                        onEvent = onEvent
                    )
                    steps.add(step)
                    logSink?.append(step)
                    onEvent(AgentEvent.StepRecorded(step))
                    if (!step.executed && (step.verdict.startsWith("denied") || step.verdict == "cancelled")) {
                        onEvent(AgentEvent.StateChanged(CompanionState.PAUSED, step.message))
                        onEvent(AgentEvent.Failed(step.message, steps))
                        return steps
                    }
                }
                val redactedSummary = steps.joinToString("; ") { it.redactedCommand }
                val summary = "Ran instant command: $redactedSummary"
                onEvent(AgentEvent.StateChanged(CompanionState.DONE, summary))
                onEvent(AgentEvent.Completed(summary, steps))
                return steps
            }

            // 2. Multi-turn streaming planner loop
            val provider = providerFactory.create(config)
            val history = mutableListOf<TurnHistoryEntry>()
            val notes = mutableListOf<String>()
            var pendingFeedback = emptyList<String>()
            var prevTurnMutating: List<MobileCommand> = emptyList()
            var repeatStreak = 0
            var totalMutatingExecuted = 0
            var refusalRetried = false
            var sentInRunTurn: Int? = null
            val unlimited = config.runUntilDone
            val maxTurns = if (unlimited) MAX_UNLIMITED_TURNS else config.maxTurns.coerceIn(1, 20)
            val promptMaxTurns = if (unlimited) 0 else maxTurns

            for (turn in 1..maxTurns) {
                currentCoroutineContext().ensureActive()

                if (turn > 1 && clockMs() - runStartMs >= maxRunMs) {
                    val timeoutMsg = "Reached run time limit (${effectiveMaxRunSec}s)."
                    onEvent(AgentEvent.StateChanged(CompanionState.PAUSED, timeoutMsg))
                    onEvent(AgentEvent.Failed(timeoutMsg, steps))
                    return steps
                }

                val thinkingLabel = if (unlimited) "Step $turn" else "Turn $turn/$maxTurns"
                onEvent(AgentEvent.StateChanged(CompanionState.THINKING, thinkingLabel))

                val obsStart = clockMs()
                val frame = observer.captureFrame(includeImage = config.providerVendor.id != "demo")
                val obsMs = (clockMs() - obsStart).coerceAtLeast(0)

                privacyBlockReason(frame, config)?.let { reason ->
                    onEvent(AgentEvent.StateChanged(CompanionState.PAUSED, reason))
                    onEvent(AgentEvent.Failed(reason, steps))
                    return steps
                }

                val turnCommands = mutableListOf<String>()
                val turnStatuses = mutableListOf<String>()
                val turnMutating = mutableListOf<MobileCommand>()
                val nextFeedback = mutableListOf<String>()
                var doneSummary: String? = null
                var abortedReason: String? = null
                var stopTurn = false
                var turnTruncated = false
                var turnMutatingFailed = false
                var turnRanMutating = false
                var turnHasWait = false
                var turnHasGuideCue = false
                var turnRefusalIntercepted = false
                var turnTypedWithoutSubmit = false
                var turnSubmittedTyping = false
                var lastSayText: String? = null
                var lastAnswerText: String? = null
                var lastActionEndMs = clockMs()
                var lastParserProse: List<String> = emptyList()

                var attempt = 0
                while (true) {
                    val meta = StreamMeta()
                    val parser = StreamingLineParser.forElements(
                        elements = frame.elements,
                        width = frame.width,
                        height = frame.height,
                        coordinateSpace = provider.coordinateSpace,
                        imageWidth = frame.imageWidth,
                        imageHeight = frame.imageHeight
                    )
                    val req = PlannerRequest(
                        userGoal = trimmedGoal,
                        frame = frame,
                        mode = effectiveMode,
                        turn = turn,
                        maxTurns = promptMaxTurns,
                        history = history.toList(),
                        appNotes = config.notesForPackage(frame.packageName),
                        languageHint = config.sttLanguage,
                        feedback = pendingFeedback,
                        sessionHistory = sessionHistory.takeLast(6),
                        notes = notes.toList(),
                        coordinateSpace = provider.coordinateSpace,
                        meta = meta
                    )

                    val streamStart = clockMs()
                    val firstChunkAt = java.util.concurrent.atomic.AtomicLong(-1L)
                    var streamError: Throwable? = null

                    suspend fun handleParsedCommand(rawCmd: MobileCommand, parsedAtMs: Long) {
                        currentCoroutineContext().ensureActive()
                        val cmd = snapPointToElement(rawCmd, frame)
                        val firstAt = firstChunkAt.get().takeIf { it >= 0L }
                        val netMs = ((firstAt ?: parsedAtMs) - streamStart).coerceAtLeast(0)
                        val infMs = (parsedAtMs - (firstAt ?: streamStart)).coerceAtLeast(0)

                        // Repeat/stuck guard: abort BEFORE executing a 3rd consecutive identical attempt
                        if (cmd.isMutating && repeatStreak >= 1 && prevTurnMutating.isNotEmpty()) {
                            val candidate = turnMutating + cmd
                            if (candidate.size <= prevTurnMutating.size &&
                                candidate == prevTurnMutating.subList(0, candidate.size)
                            ) {
                                abortedReason = STUCK_ABORT_MESSAGE
                                stopTurn = true
                                return
                            }
                        }

                        if (cmd is MobileCommand.Nav &&
                            cmd.action == MobileNavAction.ENTER &&
                            turnTypedWithoutSubmit &&
                            effectiveMode != AgentMode.DRY_RUN &&
                            effectiveMode != AgentMode.GUIDE
                        ) {
                            // Brief human-like pause so autocomplete/IME action key updates after typing
                            delay(180L)
                        }

                        if (cmd.isMutating) {
                            turnMutating.add(cmd)
                            when (cmd) {
                                is MobileCommand.TypeText -> {
                                    if (cmd.text.contains('\n') || cmd.text.contains('\r')) {
                                        turnSubmittedTyping = true
                                    } else {
                                        turnTypedWithoutSubmit = true
                                    }
                                }
                                is MobileCommand.ElementType -> {
                                    if (cmd.text.contains('\n') || cmd.text.contains('\r')) {
                                        turnSubmittedTyping = true
                                    } else {
                                        turnTypedWithoutSubmit = true
                                    }
                                }
                                is MobileCommand.Nav -> {
                                    if (cmd.action == MobileNavAction.ENTER && turnTypedWithoutSubmit) {
                                        turnSubmittedTyping = true
                                    }
                                }
                                else -> Unit
                            }
                        }

                        val isSendCmd = cmd.isMutating && isSendLikeCommand(cmd, frame, trimmedGoal)
                        val dupSendReason = if (isSendCmd && sentInRunTurn != null && sentInRunTurn!! < turn) {
                            "Duplicate send guard: a message was already sent in turn $sentInRunTurn of this run"
                        } else {
                            null
                        }
                        val finalStepReason = if (dupSendReason == null &&
                            config.confirmFinalStep &&
                            effectiveMode != AgentMode.DRY_RUN &&
                            effectiveMode != AgentMode.GUIDE &&
                            shouldConfirmFinalStep(cmd, frame, turn)
                        ) {
                            "Final step approval: confirm before completing this action"
                        } else {
                            null
                        }

                        val refusalText = when (cmd) {
                            is MobileCommand.Say -> cmd.text
                            is MobileCommand.Answer -> cmd.text
                            is MobileCommand.Done -> cmd.summary
                            else -> null
                        }
                        val isRefusalCmd = refusalText != null &&
                            effectiveMode != AgentMode.GUIDE &&
                            totalMutatingExecuted == 0 &&
                            turnMutating.isEmpty() &&
                            !turnHasWait &&
                            !refusalRetried &&
                            turn < maxTurns &&
                            isPrematureCapabilityRefusal(refusalText)

                        val step = runCommand(
                            command = cmd,
                            frame = frame,
                            mode = effectiveMode,
                            gate = gate,
                            confirmTimeoutMs = confirmTimeoutMs,
                            forceAlwaysAskReason = dupSendReason ?: finalStepReason,
                            turn = turn,
                            source = provider.name,
                            obsMs = obsMs,
                            netMs = netMs,
                            infMs = infMs,
                            suppressReplyEvent = isRefusalCmd,
                            onEvent = onEvent
                        )
                        steps.add(step)
                        turnCommands.add(step.redactedCommand)
                        logSink?.append(step)
                        onEvent(AgentEvent.StepRecorded(step))

                        val deniedOrCancelled = !step.executed &&
                            (step.verdict.startsWith("denied") || step.verdict == "cancelled")
                        if (deniedOrCancelled) {
                            turnStatuses.add("${step.redactedCommand}: ${step.verdict}")
                            abortedReason = step.message
                            stopTurn = true
                            return
                        }

                        if (isRefusalCmd) {
                            turnRefusalIntercepted = true
                            turnStatuses.add("${step.redactedCommand}: intercepted (capability refusal)")
                            stopTurn = true
                            return
                        }

                        when (cmd) {
                            is MobileCommand.Say -> {
                                lastSayText = cmd.text
                                turnHasGuideCue = true
                                turnStatuses.add("${step.redactedCommand}: ok")
                            }
                            is MobileCommand.Answer -> {
                                lastAnswerText = cmd.text
                                turnHasGuideCue = true
                                turnStatuses.add("${step.redactedCommand}: ok")
                            }
                            is MobileCommand.Done -> {
                                doneSummary = cmd.summary
                                turnStatuses.add("${step.redactedCommand}: ok")
                            }
                            is MobileCommand.Note -> {
                                val cleanNote = cmd.text.trim()
                                if (cleanNote.isNotEmpty()) {
                                    if (notes.size >= MAX_NOTES) notes.removeAt(0)
                                    notes.add(cleanNote)
                                }
                                turnStatuses.add("${step.redactedCommand}: ok")
                            }
                            is MobileCommand.Wait -> {
                                turnHasWait = true
                                turnStatuses.add("${step.redactedCommand}: ok")
                            }
                            else -> {
                                if (isGuideVisualCue(cmd)) {
                                    turnHasGuideCue = true
                                }
                                if (cmd.isMutating) {
                                    lastActionEndMs = clockMs()
                                    val failedMutating = effectiveMode != AgentMode.DRY_RUN && !step.executed
                                    if (failedMutating) {
                                        turnMutatingFailed = true
                                        turnStatuses.add("${step.redactedCommand}: failed (${step.message})")
                                        nextFeedback.add(
                                            "Command '${step.redactedCommand}' failed: ${step.message}. " +
                                                "Try a DIFFERENT way to achieve the goal (another control, scroll, back, or alternate app like Google/Chrome/Settings)."
                                        )
                                        stopTurn = true
                                    } else {
                                        if (step.executed) {
                                            turnRanMutating = true
                                            totalMutatingExecuted++
                                            if (isSendCmd && sentInRunTurn == null) {
                                                sentInRunTurn = turn
                                            }
                                            turnStatuses.add("${step.redactedCommand}: ok")
                                        } else {
                                            totalMutatingExecuted++
                                            turnStatuses.add("${step.redactedCommand}: simulated")
                                        }
                                    }
                                } else {
                                    turnStatuses.add("${step.redactedCommand}: ok")
                                }
                            }
                        }
                    }

                    // Non-blocking SSE-to-executor pipeline: decouple HTTP stream reads from slow confirmations/waits
                    coroutineScope {
                        val channel = Channel<StreamItem>(Channel.UNLIMITED)
                        val producer = launch {
                            try {
                                var lastErrorCount = 0
                                provider.streamCommands(req).collect { chunk ->
                                    currentCoroutineContext().ensureActive()
                                    if (firstChunkAt.get() < 0L) firstChunkAt.compareAndSet(-1L, clockMs())
                                    var idx = 0
                                    while (idx < chunk.length) {
                                        val nl = chunk.indexOf('\n', idx)
                                        val piece = if (nl >= 0) chunk.substring(idx, nl + 1) else chunk.substring(idx)
                                        idx = if (nl >= 0) nl + 1 else chunk.length
                                        val parsed = parser.feed(piece)
                                        val now = clockMs()
                                        while (lastErrorCount < parser.errors.size) {
                                            channel.send(StreamItem.ParseError(parser.errors[lastErrorCount++]))
                                        }
                                        for (cmd in parsed) {
                                            channel.send(StreamItem.Cmd(cmd, now))
                                        }
                                    }
                                }
                                if (meta.truncated) {
                                    // Drop incomplete trailing line rather than executing a cut-off command
                                    turnTruncated = true
                                } else {
                                    val flushed = parser.flush()
                                    val now = clockMs()
                                    while (lastErrorCount < parser.errors.size) {
                                        channel.send(StreamItem.ParseError(parser.errors[lastErrorCount++]))
                                    }
                                    for (cmd in flushed) {
                                        channel.send(StreamItem.Cmd(cmd, now))
                                    }
                                }
                                channel.close()
                            } catch (ce: CancellationException) {
                                channel.close()
                                throw ce
                            } catch (t: Throwable) {
                                streamError = t
                                channel.close()
                            }
                        }

                        try {
                            for (item in channel) {
                                currentCoroutineContext().ensureActive()
                                if (abortedReason != null || doneSummary != null || stopTurn) {
                                    producer.cancel()
                                    break
                                }
                                when (item) {
                                    is StreamItem.ParseError -> {
                                        nextFeedback.add(item.error)
                                        stopTurn = true
                                        producer.cancel()
                                        break
                                    }
                                    is StreamItem.Cmd -> {
                                        handleParsedCommand(item.command, item.parsedAtMs)
                                        if (abortedReason != null || doneSummary != null || stopTurn) {
                                            producer.cancel()
                                            break
                                        }
                                    }
                                }
                            }
                        } finally {
                            if (producer.isActive) {
                                producer.cancel()
                            }
                        }
                        producer.join()
                    }

                    lastParserProse = parser.prose.toList()

                    val err = streamError
                    if (err != null && abortedReason == null && doneSummary == null) {
                        if (err is ProviderException && err.transient && turnCommands.isEmpty() && attempt == 0) {
                            attempt++
                            val waitSec = err.retryAfterSeconds?.coerceIn(1L, 5L) ?: 1L
                            onEvent(AgentEvent.StateChanged(CompanionState.THINKING, "Temporary blip — retrying..."))
                            delay(waitSec * 1_000L)
                            continue
                        }
                        throw err
                    }
                    break
                }

                if (turnTruncated) {
                    nextFeedback.add("Your reply was cut off at the token limit; last incomplete line did not run.")
                }

                if (abortedReason != null) {
                    onEvent(AgentEvent.StateChanged(CompanionState.PAUSED, abortedReason!!))
                    onEvent(AgentEvent.Failed(abortedReason!!, steps))
                    return steps
                }

                if (turnRefusalIntercepted && turnMutating.isEmpty() && !turnHasWait) {
                    refusalRetried = true
                    nextFeedback.add(CAPABILITY_REFUSAL_COACHING)
                    val turnStatus = turnStatuses.joinToString("; ").ifBlank { "intercepted" }
                    history.add(TurnHistoryEntry(turn, turnCommands, "intercepted", turnStatus))
                    pendingFeedback = nextFeedback.toList()
                    continue
                }

                if (doneSummary != null) {
                    onEvent(AgentEvent.StateChanged(CompanionState.DONE, doneSummary!!))
                    onEvent(AgentEvent.Completed(doneSummary!!, steps))
                    return steps
                }

                // In GUIDE mode, stop cleanly after the first turn that emitted valid guide cues
                if (effectiveMode == AgentMode.GUIDE && turnHasGuideCue) {
                    val summary = lastAnswerText?.let { Redactor.redactFreeText(it).take(240) }
                        ?: lastSayText
                        ?: "Guide cues shown on screen."
                    onEvent(AgentEvent.StateChanged(CompanionState.DONE, summary))
                    onEvent(AgentEvent.Completed(summary, steps))
                    return steps
                }

                // say-only turn (no mutating action, no wait, no answer, no done, no error): ask user and pause
                if (lastSayText != null &&
                    lastAnswerText == null &&
                    turnMutating.isEmpty() &&
                    !turnHasWait &&
                    nextFeedback.isEmpty()
                ) {
                    onEvent(AgentEvent.StateChanged(CompanionState.PAUSED, lastSayText!!))
                    onEvent(AgentEvent.Asked(lastSayText!!, steps))
                    return steps
                }

                // answer-only turn (without done, no mutating action, no wait): complete cleanly
                if (lastAnswerText != null && turnMutating.isEmpty() && !turnHasWait) {
                    val summary = Redactor.redactFreeText(lastAnswerText!!).take(240)
                    onEvent(AgentEvent.StateChanged(CompanionState.DONE, summary))
                    onEvent(AgentEvent.Completed(summary, steps))
                    return steps
                }

                if (turnCommands.isEmpty()) {
                    if (nextFeedback.isNotEmpty() && turn < maxTurns) {
                        pendingFeedback = nextFeedback.toList()
                        continue
                    }
                    val proseFallback = lastParserProse.joinToString(" ").trim()
                    if (proseFallback.isNotEmpty() &&
                        effectiveMode != AgentMode.GUIDE &&
                        totalMutatingExecuted == 0 &&
                        !refusalRetried &&
                        turn < maxTurns &&
                        isPrematureCapabilityRefusal(proseFallback)
                    ) {
                        refusalRetried = true
                        pendingFeedback = listOf(CAPABILITY_REFUSAL_COACHING)
                        continue
                    }
                    val summary = proseFallback.ifBlank { "Model returned no executable commands." }
                    onEvent(AgentEvent.StateChanged(CompanionState.DONE, summary))
                    onEvent(AgentEvent.Completed(summary, steps))
                    return steps
                }

                // Wait for UI settle after live mutating commands and detect no-progress repeats
                var uiChanged = true
                if (turnMutating.isNotEmpty() &&
                    effectiveMode != AgentMode.DRY_RUN &&
                    effectiveMode != AgentMode.GUIDE &&
                    turnRanMutating
                ) {
                    uiChanged = observer.awaitUiSettle(lastActionEndMs, settleTimeoutMs)
                    if (!uiChanged) {
                        val lastCmdLabel = turnCommands.lastOrNull() ?: "last action"
                        nextFeedback.add(
                            "No visible screen change after $lastCmdLabel. Try a DIFFERENT approach " +
                                "(another button/coordinate, scroll, back, quick_settings, or another app like Google/Chrome/Maps/Settings)."
                        )
                    }
                }

                if (turnMutating.isNotEmpty()) {
                    val repeatedTyping = turnTypedWithoutSubmit && !turnSubmittedTyping && turnMutating == prevTurnMutating
                    val repeatedNoProgress = turnMutating == prevTurnMutating && (!uiChanged || repeatedTyping)
                    if (repeatedNoProgress) {
                        repeatStreak++
                        if (repeatStreak == 1) {
                            nextFeedback.add(
                                "You repeated the exact same actions as last turn (${turnCommands.joinToString("; ")}) " +
                                    "without progress. Switch to a completely DIFFERENT way or app (e.g. Chrome/Google search, Maps, Settings, or home) to achieve the goal; repeating again will stop."
                            )
                        }
                    } else {
                        repeatStreak = 0
                    }
                    prevTurnMutating = turnMutating.toList()
                }

                val turnOutcome = when {
                    turnMutatingFailed -> "failed"
                    effectiveMode == AgentMode.DRY_RUN -> "simulated"
                    else -> "executed"
                }
                val turnStatus = turnStatuses.joinToString("; ").ifBlank { turnOutcome }
                history.add(TurnHistoryEntry(turn, turnCommands, turnOutcome, turnStatus))
                pendingFeedback = nextFeedback.toList()
            }

            val limitMsg = "Reached turn limit ($maxTurns turns)."
            onEvent(AgentEvent.StateChanged(CompanionState.DONE, limitMsg))
            onEvent(AgentEvent.Completed(limitMsg, steps))
            return steps
        } catch (ce: CancellationException) {
            onEvent(AgentEvent.StateChanged(CompanionState.PAUSED, "Stopped by user"))
            throw ce
        } catch (e: Exception) {
            val msg = e.message ?: "Unexpected agent error"
            onEvent(AgentEvent.StateChanged(CompanionState.ERROR, msg))
            onEvent(AgentEvent.Failed(msg, steps))
            return steps
        }
    }

    private fun privacyBlockReason(frame: ScreenFrame, config: SkyTapConfig): String? {
        if (config.hidePasswordManagers &&
            (frame.isPasswordManagerForeground || PasswordManagers.isPasswordManager(frame.packageName))
        ) {
            return "Paused: password manager (${frame.appLabel.ifBlank { frame.packageName }}) is open and protected."
        }
        val allowedPkg = config.privateAppPackage.trim()
        if (allowedPkg.isNotBlank()) {
            val currentPkg = frame.packageName.trim()
            if (currentPkg.isBlank() || !currentPkg.equals(allowedPkg, ignoreCase = true)) {
                val front = currentPkg.ifBlank { "unknown app" }
                return "Paused (Private Mode): only '$allowedPkg' is shared, but '$front' is in front."
            }
        }
        return null
    }

    private suspend fun runCommand(
        command: MobileCommand,
        frame: ScreenFrame,
        mode: AgentMode,
        gate: SafetyGate,
        confirmTimeoutMs: Long,
        forceAlwaysAskReason: String?,
        turn: Int,
        source: String,
        obsMs: Long,
        netMs: Long,
        infMs: Long,
        suppressReplyEvent: Boolean = false,
        onEvent: (AgentEvent) -> Unit
    ): RunStepLog {
        val redacted = command.redactedSummary(frame.elements)
        val gateStart = clockMs()
        val rawVerdict = gate.evaluate(command, frame, mode)
        val verdict = applyDuplicateSendGuard(rawVerdict, forceAlwaysAskReason, redacted)
        val gateMs = (clockMs() - gateStart).coerceAtLeast(0)

        when (verdict) {
            is SafetyVerdict.Deny -> {
                return RunStepLog(
                    timestampMs = clockMs(),
                    turn = turn,
                    source = source,
                    redactedCommand = redacted,
                    verdict = "denied",
                    executed = false,
                    message = verdict.reason,
                    timing = ActionTiming(obsMs, netMs, infMs, gateMs, 0, obsMs + netMs + infMs + gateMs)
                )
            }

            is SafetyVerdict.Confirm -> {
                if (mode == AgentMode.DRY_RUN) {
                    // In Dry-run nothing is injected; report "would ask" and show preview animation
                    val dispatchStart = clockMs()
                    val res = executor.execute(command, frame, mode)
                    val dispatchMs = (clockMs() - dispatchStart).coerceAtLeast(0)
                    return RunStepLog(
                        timestampMs = clockMs(),
                        turn = turn,
                        source = source,
                        redactedCommand = redacted,
                        verdict = if (verdict.alwaysAsk) "would-ask (always)" else "would-ask",
                        executed = res.ok && !res.dryRunSimulated && !command.isMutating,
                        message = "Dry-run would ask: ${verdict.reason}",
                        timing = ActionTiming(obsMs, netMs, infMs, gateMs, dispatchMs, obsMs + netMs + infMs + gateMs + dispatchMs)
                    )
                }

                val target = resolveConfirmTarget(command, frame)
                onEvent(AgentEvent.ConfirmTargetPreview(target))
                val approved = try {
                    onEvent(AgentEvent.StateChanged(CompanionState.CONFIRMING, verdict.reason))
                    withTimeoutOrNull(confirmTimeoutMs) {
                        confirmHandler.requestConfirmation(
                            summary = verdict.actionSummary,
                            reason = verdict.reason,
                            alwaysAsk = verdict.alwaysAsk,
                            timeoutMs = confirmTimeoutMs
                        )
                    } ?: false
                } finally {
                    onEvent(AgentEvent.ConfirmTargetPreview(null))
                }

                if (!approved) {
                    return RunStepLog(
                        timestampMs = clockMs(),
                        turn = turn,
                        source = source,
                        redactedCommand = redacted,
                        verdict = "cancelled",
                        executed = false,
                        message = "User declined or confirmation timed out: ${verdict.reason}",
                        timing = ActionTiming(obsMs, netMs, infMs, gateMs, 0, obsMs + netMs + infMs + gateMs)
                    )
                }
            }

            is SafetyVerdict.Allow -> Unit
        }

        // Handle wait directly without hitting executor
        if (command is MobileCommand.Wait) {
            delay(command.ms)
            return RunStepLog(
                timestampMs = clockMs(),
                turn = turn,
                source = source,
                redactedCommand = redacted,
                verdict = "allow",
                executed = true,
                message = "Waited ${command.ms}ms",
                timing = ActionTiming(obsMs, netMs, infMs, gateMs, command.ms, obsMs + netMs + infMs + gateMs + command.ms)
            )
        }

        if (command is MobileCommand.Say) {
            if (!suppressReplyEvent) {
                onEvent(AgentEvent.SayReply(command.text))
            }
            return RunStepLog(
                timestampMs = clockMs(),
                turn = turn,
                source = source,
                redactedCommand = redacted,
                verdict = if (suppressReplyEvent) "intercepted" else "allow",
                executed = !suppressReplyEvent,
                message = command.text,
                timing = ActionTiming(obsMs, netMs, infMs, gateMs, 0, obsMs + netMs + infMs + gateMs)
            )
        }

        if (command is MobileCommand.Answer) {
            if (!suppressReplyEvent) {
                onEvent(AgentEvent.AnswerCard(command.text))
            }
            return RunStepLog(
                timestampMs = clockMs(),
                turn = turn,
                source = source,
                redactedCommand = redacted,
                verdict = if (suppressReplyEvent) "intercepted" else "allow",
                executed = !suppressReplyEvent,
                message = Redactor.redactFreeText(command.text).take(200),
                timing = ActionTiming(obsMs, netMs, infMs, gateMs, 0, obsMs + netMs + infMs + gateMs)
            )
        }

        if (command is MobileCommand.Note) {
            return RunStepLog(
                timestampMs = clockMs(),
                turn = turn,
                source = source,
                redactedCommand = redacted,
                verdict = "allow",
                executed = true,
                message = "Saved note",
                timing = ActionTiming(obsMs, netMs, infMs, gateMs, 0, obsMs + netMs + infMs + gateMs)
            )
        }

        if (command is MobileCommand.Done) {
            return RunStepLog(
                timestampMs = clockMs(),
                turn = turn,
                source = source,
                redactedCommand = redacted,
                verdict = if (suppressReplyEvent) "intercepted" else "allow",
                executed = !suppressReplyEvent,
                message = command.summary,
                timing = ActionTiming(obsMs, netMs, infMs, gateMs, 0, obsMs + netMs + infMs + gateMs)
            )
        }

        val stateDuringAct = if (mode == AgentMode.GUIDE) CompanionState.GUIDING else CompanionState.ACTING
        onEvent(AgentEvent.StateChanged(stateDuringAct, redacted))

        val dispatchStart = clockMs()
        val res = executor.execute(command, frame, mode)
        val dispatchMs = (clockMs() - dispatchStart).coerceAtLeast(0)

        return RunStepLog(
            timestampMs = clockMs(),
            turn = turn,
            source = source,
            redactedCommand = redacted,
            verdict = when (verdict) {
                is SafetyVerdict.Allow -> if (verdict.fastPath) "allow (fast)" else "allow"
                is SafetyVerdict.Confirm -> "confirmed"
                is SafetyVerdict.Deny -> "denied"
            },
            executed = res.ok && !res.dryRunSimulated && !(mode == AgentMode.DRY_RUN && command.isMutating),
            message = res.message,
            timing = ActionTiming(
                observationMs = obsMs,
                networkMs = netMs,
                inferenceMs = infMs,
                gateMs = gateMs,
                dispatchMs = dispatchMs,
                totalMs = obsMs + netMs + infMs + gateMs + dispatchMs
            )
        )
    }

    private fun applyDuplicateSendGuard(
        verdict: SafetyVerdict,
        forceAlwaysAskReason: String?,
        redactedSummary: String
    ): SafetyVerdict {
        if (forceAlwaysAskReason == null || verdict is SafetyVerdict.Deny) return verdict
        return when (verdict) {
            is SafetyVerdict.Confirm -> {
                if (verdict.alwaysAsk) {
                    verdict.copy(reason = "${verdict.reason}; $forceAlwaysAskReason")
                } else {
                    verdict.copy(reason = "$forceAlwaysAskReason (${verdict.reason})", alwaysAsk = true)
                }
            }
            is SafetyVerdict.Allow -> SafetyVerdict.Confirm(
                reason = forceAlwaysAskReason,
                alwaysAsk = true,
                actionSummary = redactedSummary
            )
            is SafetyVerdict.Deny -> verdict
        }
    }

    private fun snapPointToElement(command: MobileCommand, frame: ScreenFrame): MobileCommand {
        if (command !is MobileCommand.PointAt) return command
        val hit = frame.elementAt(command.x, command.y) ?: return command
        return MobileCommand.PointAt(
            x = hit.bounds.centerX,
            y = hit.bounds.centerY,
            label = command.label.ifBlank { hit.bestName().take(120) }
        )
    }

    private fun resolveConfirmTarget(command: MobileCommand, frame: ScreenFrame): ConfirmTarget? = when (command) {
        is MobileCommand.ElementPress -> frame.elementById(command.elementId)?.toConfirmTarget()
        is MobileCommand.ElementDoubleTap -> frame.elementById(command.elementId)?.toConfirmTarget()
        is MobileCommand.ElementLongPress -> frame.elementById(command.elementId)?.toConfirmTarget()
        is MobileCommand.ElementType -> frame.elementById(command.elementId)?.toConfirmTarget()
        is MobileCommand.ElementFocus -> frame.elementById(command.elementId)?.toConfirmTarget()
        is MobileCommand.ElementScroll -> frame.elementById(command.elementId)?.toConfirmTarget()
        is MobileCommand.Tap -> {
            val hit = frame.elementAt(command.x, command.y)
            ConfirmTarget(hit?.bounds, command.x, command.y, hit?.bestName().orEmpty())
        }
        is MobileCommand.DoubleTap -> {
            val hit = frame.elementAt(command.x, command.y)
            ConfirmTarget(hit?.bounds, command.x, command.y, hit?.bestName().orEmpty())
        }
        is MobileCommand.LongPress -> {
            val hit = frame.elementAt(command.x, command.y)
            ConfirmTarget(hit?.bounds, command.x, command.y, hit?.bestName().orEmpty())
        }
        is MobileCommand.Swipe -> ConfirmTarget(null, command.x1, command.y1, "swipe")
        is MobileCommand.TypeText -> frame.focusedElement()?.toConfirmTarget()
        is MobileCommand.Nav -> if (command.action == MobileNavAction.ENTER) frame.focusedElement()?.toConfirmTarget() else null
        else -> null
    }

    private fun UiElement.toConfirmTarget(): ConfirmTarget =
        ConfirmTarget(bounds = bounds, pointX = bounds.centerX, pointY = bounds.centerY, label = bestName())

    private fun isGuideVisualCue(command: MobileCommand): Boolean = when (command) {
        is MobileCommand.PointAt,
        is MobileCommand.ElementPoint,
        is MobileCommand.Circle,
        is MobileCommand.ElementCircle,
        is MobileCommand.Highlight,
        is MobileCommand.ElementHighlight,
        is MobileCommand.ElementBox,
        is MobileCommand.StepBadge,
        is MobileCommand.ElementStepBadge,
        is MobileCommand.Arrow -> true
        else -> false
    }

    private fun isSendLikeCommand(command: MobileCommand, frame: ScreenFrame, userGoal: String): Boolean {
        return when (command) {
            is MobileCommand.ElementPress -> hasSendName(listOfNotNull(frame.elementById(command.elementId)))
            is MobileCommand.ElementDoubleTap -> hasSendName(listOfNotNull(frame.elementById(command.elementId)))
            is MobileCommand.Tap -> hasSendName(frame.elementsAt(command.x, command.y))
            is MobileCommand.DoubleTap -> hasSendName(frame.elementsAt(command.x, command.y))
            is MobileCommand.TypeText -> command.text.contains('\n') || command.text.contains('\r')
            is MobileCommand.ElementType -> command.text.contains('\n') || command.text.contains('\r')
            is MobileCommand.Nav -> {
                if (command.action != MobileNavAction.ENTER) return false
                val focused = frame.focusedElement()
                if (focused != null && isSearchField(focused)) return false
                val inChatApp = CHAT_APP_REGEX.containsMatchIn("${frame.packageName} ${frame.appLabel}")
                val inMsgField = focused != null && MESSAGE_FIELD_REGEX.containsMatchIn(focused.allNames().joinToString(" "))
                val sendGoal = SEND_GOAL_REGEX.containsMatchIn(userGoal)
                inChatApp || inMsgField || sendGoal
            }
            else -> false
        }
    }

    private fun hasSendName(targets: List<UiElement>): Boolean =
        targets.any { el ->
            val joined = el.allNames().joinToString(" ")
            joined.isNotBlank() && SEND_CONTROL_REGEX.containsMatchIn(joined)
        }

    private fun isSearchField(el: UiElement): Boolean =
        SEARCH_FIELD_REGEX.containsMatchIn(el.allNames().joinToString(" "))

    private fun shouldConfirmFinalStep(command: MobileCommand, frame: ScreenFrame, turn: Int): Boolean {
        if (turn < 2) return false
        return when (command) {
            is MobileCommand.ElementPress -> {
                val target = frame.elementById(command.elementId)
                target == null || (!target.editable && !isSearchField(target))
            }
            is MobileCommand.ElementDoubleTap -> {
                val target = frame.elementById(command.elementId)
                target == null || (!target.editable && !isSearchField(target))
            }
            is MobileCommand.Tap -> {
                val targets = frame.elementsAt(command.x, command.y)
                targets.none { it.editable || isSearchField(it) }
            }
            is MobileCommand.DoubleTap -> {
                val targets = frame.elementsAt(command.x, command.y)
                targets.none { it.editable || isSearchField(it) }
            }
            is MobileCommand.Nav -> {
                if (command.action != MobileNavAction.ENTER) return false
                val focused = frame.focusedElement()
                focused == null || !isSearchField(focused)
            }
            else -> false
        }
    }

    companion object {
        const val MAX_NOTES = 8
        const val MAX_UNLIMITED_TURNS = 100
        const val STUCK_ABORT_MESSAGE = "Stopped: actions repeated without progress"
        const val CAPABILITY_REFUSAL_COACHING =
            "You ARE controlling the user's Android phone — do NOT say you lack access. " +
                "Act like a human using the phone: open \"Location Settings\" or quick_settings to enable Location if needed, " +
                "or open \"Google Maps\", \"Google\", \"Chrome\", or \"Settings\" to get the real answer from the screen, then reply."

        private val CAPABILITY_REFUSAL_REGEX = Regex(
            "(?:don't|do not)\\s+have\\s+(?:access|real-?time\\s+access)|" +
                "(?:cannot|can't|unable\\s+to)\\s+(?:access|browse|check|enable\\s+location|turn\\s+on|determine\\s+your|see\\s+your\\s+location|get\\s+your\\s+(?:current\\s+)?location)|" +
                "\\bno\\s+(?:access\\s+to|internet\\s+access|real-?time\\s+access)\\b|" +
                "(?:don't|do not)\\s+know\\s+your\\s+current\\s+location|" +
                "\\bas\\s+an\\s+ai\\b|" +
                "\\bas\\s+a\\s+language\\s+model\\b",
            RegexOption.IGNORE_CASE
        )

        fun isPrematureCapabilityRefusal(text: String): Boolean {
            if (text.isBlank()) return false
            val normalized = text
                .replace('\u2019', '\'')
                .replace('\u2018', '\'')
            return CAPABILITY_REFUSAL_REGEX.containsMatchIn(normalized)
        }

        private val SEND_CONTROL_REGEX = Regex(
            "(?<![\\p{L}\\p{N}])(?:send|post|publish|tweet|reply|submit|" +
                "bhej(?:o|iye|ein|en|na|do|de)?|enviar|envie|отправ\\w*)(?![\\p{L}\\p{N}])|" +
                "भेज|发送|發送|送信|보내|전송",
            RegexOption.IGNORE_CASE
        )
        private val CHAT_APP_REGEX = Regex(
            "whatsapp|telegram|signal|messenger|messages|mms|sms|slack|discord|teams|gmail|mail|outlook|chat|instagram|twitter",
            RegexOption.IGNORE_CASE
        )
        private val MESSAGE_FIELD_REGEX = Regex(
            "\\b(?:message|reply|compose|comment|chat|post|caption|email)\\b",
            RegexOption.IGNORE_CASE
        )
        private val SEARCH_FIELD_REGEX = Regex("\\b(?:search|find|query|url|address)\\b", RegexOption.IGNORE_CASE)
        private val SEND_GOAL_REGEX = Regex(
            "\\b(?:send|reply|message|text|email|mail|post|tweet|submit|bhej)\\b",
            RegexOption.IGNORE_CASE
        )

        fun settleTimeoutForPace(actionPace: String): Long = when (actionPace.trim().lowercase(Locale.ROOT)) {
            "careful" -> 1_800L
            "fast" -> 700L
            else -> 1_200L
        }
    }
}
