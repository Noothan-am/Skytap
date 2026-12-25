package com.skytap.core.agent

import com.skytap.core.commands.MobileCommand
import com.skytap.core.commands.StreamingLineParser
import com.skytap.core.instant.InstantCommands
import com.skytap.core.model.ActionTiming
import com.skytap.core.model.AgentMode
import com.skytap.core.model.CompanionState
import com.skytap.core.model.RunStepLog
import com.skytap.core.model.ScreenFrame
import com.skytap.core.model.SkyTapConfig
import com.skytap.core.providers.PlannerRequest
import com.skytap.core.providers.ProviderFactory
import com.skytap.core.providers.TurnHistoryEntry
import com.skytap.core.safety.PasswordManagers
import com.skytap.core.safety.SafetyGate
import com.skytap.core.safety.SafetyVerdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

interface ScreenObserver {
    suspend fun captureFrame(includeImage: Boolean): ScreenFrame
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

sealed class AgentEvent {
    data class StateChanged(val state: CompanionState, val detail: String = "") : AgentEvent()
    data class SayReply(val text: String) : AgentEvent()
    data class StepRecorded(val step: RunStepLog) : AgentEvent()
    data class Completed(val summary: String, val steps: List<RunStepLog>) : AgentEvent()
    data class Failed(val reason: String, val steps: List<RunStepLog>) : AgentEvent()
}

/**
 * Core SkyTap mobile execution loop:
 * 1. Enforces privacy locks (Private App Mode, Password Manager blackout, Touch opt-in).
 * 2. Matches instant commands (<1 ms, zero model call).
 * 3. Streams model commands line-by-line and executes each line as its newline arrives.
 * 4. Runs every command through SafetyGate before dispatch; timeout/no-answer = deny.
 * 5. Records 6-clock timing telemetry with automatic typed-text redaction.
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
    suspend fun run(
        userGoal: String,
        config: SkyTapConfig,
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
            val maxTurns = config.maxTurns.coerceIn(1, 20)

            for (turn in 1..maxTurns) {
                currentCoroutineContext().ensureActive()
                onEvent(AgentEvent.StateChanged(CompanionState.THINKING, "Turn $turn/$maxTurns"))

                val obsStart = clockMs()
                val frame = observer.captureFrame(includeImage = config.providerVendor.id != "demo")
                val obsMs = (clockMs() - obsStart).coerceAtLeast(0)

                privacyBlockReason(frame, config)?.let { reason ->
                    onEvent(AgentEvent.StateChanged(CompanionState.PAUSED, reason))
                    onEvent(AgentEvent.Failed(reason, steps))
                    return steps
                }

                val parser = StreamingLineParser.forElements(frame.elements, frame.width, frame.height)
                val req = PlannerRequest(
                    userGoal = trimmedGoal,
                    frame = frame,
                    mode = effectiveMode,
                    turn = turn,
                    maxTurns = maxTurns,
                    history = history.toList(),
                    appNotes = config.notesForPackage(frame.packageName),
                    languageHint = config.sttLanguage
                )

                val turnCommands = mutableListOf<String>()
                var doneSummary: String? = null
                var abortedReason: String? = null
                val streamStart = clockMs()
                var firstChunkAt: Long? = null

                suspend fun handleParsedCommand(cmd: MobileCommand) {
                    currentCoroutineContext().ensureActive()
                    val now = clockMs()
                    val netMs = (firstChunkAt ?: now) - streamStart
                    val infMs = (now - (firstChunkAt ?: streamStart)).coerceAtLeast(0)

                    when (cmd) {
                        is MobileCommand.Say -> {
                            onEvent(AgentEvent.SayReply(cmd.text))
                        }
                        is MobileCommand.Done -> {
                            doneSummary = cmd.summary
                        }
                        else -> Unit
                    }

                    val step = runCommand(
                        command = cmd,
                        frame = frame,
                        mode = effectiveMode,
                        gate = gate,
                        turn = turn,
                        source = provider.name,
                        obsMs = obsMs,
                        netMs = netMs.coerceAtLeast(0),
                        infMs = infMs,
                        onEvent = onEvent
                    )
                    steps.add(step)
                    turnCommands.add(step.redactedCommand)
                    logSink?.append(step)
                    onEvent(AgentEvent.StepRecorded(step))

                    if (!step.executed && (step.verdict.startsWith("denied") || step.verdict == "cancelled")) {
                        abortedReason = step.message
                    }
                }

                provider.streamCommands(req).collect { chunk ->
                    currentCoroutineContext().ensureActive()
                    if (firstChunkAt == null) firstChunkAt = clockMs()
                    val parsed = parser.feed(chunk)
                    for (cmd in parsed) {
                        if (abortedReason != null || doneSummary != null) break
                        handleParsedCommand(cmd)
                    }
                }

                if (abortedReason == null && doneSummary == null) {
                    for (cmd in parser.flush()) {
                        if (abortedReason != null || doneSummary != null) break
                        handleParsedCommand(cmd)
                    }
                }

                if (abortedReason != null) {
                    onEvent(AgentEvent.StateChanged(CompanionState.PAUSED, abortedReason!!))
                    onEvent(AgentEvent.Failed(abortedReason!!, steps))
                    return steps
                }

                if (doneSummary != null) {
                    onEvent(AgentEvent.StateChanged(CompanionState.DONE, doneSummary!!))
                    onEvent(AgentEvent.Completed(doneSummary!!, steps))
                    return steps
                }

                if (turnCommands.isEmpty()) {
                    val proseFallback = parser.prose.joinToString(" ").trim()
                    val summary = proseFallback.ifBlank { "Model returned no executable commands." }
                    onEvent(AgentEvent.StateChanged(CompanionState.DONE, summary))
                    onEvent(AgentEvent.Completed(summary, steps))
                    return steps
                }

                history.add(TurnHistoryEntry(turn, turnCommands, "executed"))
                // Brief settle window for Android UI animations before next observation
                if (effectiveMode != AgentMode.DRY_RUN && effectiveMode != AgentMode.GUIDE) {
                    delay(260L)
                }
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
        turn: Int,
        source: String,
        obsMs: Long,
        netMs: Long,
        infMs: Long,
        onEvent: (AgentEvent) -> Unit
    ): RunStepLog {
        val redacted = command.redactedSummary(frame.elements)
        val gateStart = clockMs()
        val verdict = gate.evaluate(command, frame, mode)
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

                onEvent(AgentEvent.StateChanged(CompanionState.CONFIRMING, verdict.reason))
                val approved = withTimeoutOrNull(30_000L) {
                    confirmHandler.requestConfirmation(
                        summary = verdict.actionSummary,
                        reason = verdict.reason,
                        alwaysAsk = verdict.alwaysAsk,
                        timeoutMs = 30_000L
                    )
                } ?: false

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

        if (command is MobileCommand.Say || command is MobileCommand.Done) {
            return RunStepLog(
                timestampMs = clockMs(),
                turn = turn,
                source = source,
                redactedCommand = redacted,
                verdict = "allow",
                executed = true,
                message = if (command is MobileCommand.Say) command.text else (command as MobileCommand.Done).summary,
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
}
