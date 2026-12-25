package com.skytap.core.providers

import com.skytap.core.model.AgentMode
import com.skytap.core.model.ScreenFrame
import com.skytap.core.model.UiElement
import kotlinx.coroutines.flow.Flow

data class TurnHistoryEntry(
    val turn: Int,
    val executedCommands: List<String>,
    val outcome: String
)

data class PlannerRequest(
    val userGoal: String,
    val frame: ScreenFrame,
    val mode: AgentMode,
    val turn: Int,
    val maxTurns: Int,
    val history: List<TurnHistoryEntry> = emptyList(),
    val appNotes: List<String> = emptyList(),
    val languageHint: String = ""
)

class ProviderException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

interface PlannerProvider {
    val name: String
    fun streamCommands(request: PlannerRequest): Flow<String>
}

/**
 * Compact prompt builder giving any multimodal LLM the mobile grammar and #N element table.
 */
object PromptBuilder {
    fun buildSystemPrompt(mode: AgentMode, languageHint: String = ""): String {
        val modeRules = if (mode == AgentMode.GUIDE) {
            """
            You are in GUIDE mode. NEVER output acting commands (no tap, swipe, scroll, type, press, open, back, home).
            Only explain briefly with `say "..."`, visually point out where the user should tap with:
              point #N "short label"
              point X Y "short label"
              circle X Y R
              highlight X Y W H
              arrow X1 Y1 X2 Y2
              clear
            Finish with `done "summary"`.
            """.trimIndent()
        } else {
            """
            You are SkyTap, a fast Android phone voice-and-screen agent.
            Write ONE command per line. Commands run immediately as each line streams.
            Prefer accessibility element IDs (#N) whenever listed in the UI table; fall back to pixel coordinates (X Y) only when needed.

            Allowed commands:
              press #N                      (tap accessibility element N)
              long_press #N                 (long-press element N)
              type #N "text"                (focus & type into editable element N)
              focus #N                      (focus element N)
              scroll #N up|down             (scroll container N)
              tap X Y                       (tap pixel coordinate X Y)
              double_tap X Y                (double-tap pixel X Y)
              long_press X Y [MS]           (long-press pixel X Y)
              swipe X1 Y1 X2 Y2 [MS]        (swipe from X1,Y1 to X2,Y2)
              scroll up|down|left|right [0.15..1.0]
              type "text"                   (type into currently focused field)
              back | home | recents | notifications | quick_settings | enter
              open "App Name"               (launch app or https:// URL)
              wait MS                       (pause 50..10000 ms)
              say "brief spoken update"     (concise reply shown/spoken to user)
              done "summary"                (end task when goal is achieved)

            Rules:
            - Output ONLY command lines — no markdown fences, no commentary.
            - Emit 1 to 3 next steps per turn, then wait for the next screen observation unless the goal is complete.
            - NEVER invent passwords, OTPs, or payment approvals; stop or let the safety gate confirm.
            - Always end with `done "..."` once the goal is visibly satisfied.
            """.trimIndent()
        }

        val langLine = if (languageHint.isNotBlank()) {
            "\nThe user's spoken language code is '$languageHint'. Write `say` and `done` text in that language; keep command verbs in English."
        } else {
            ""
        }

        return modeRules + langLine
    }

    fun buildUserMessage(request: PlannerRequest): String = buildString {
        appendLine("User request: ${request.userGoal}")
        appendLine("Turn: ${request.turn}/${request.maxTurns} | Mode: ${request.mode.label}")
        appendLine("Screen: ${request.frame.width}x${request.frame.height} px")
        if (request.frame.appLabel.isNotBlank() || request.frame.packageName.isNotBlank()) {
            appendLine("Foreground app: ${request.frame.appLabel.ifBlank { request.frame.packageName }} (${request.frame.packageName})")
        }
        if (request.appNotes.isNotEmpty()) {
            appendLine("\nUser notes for this app:")
            request.appNotes.forEach { appendLine("- $it") }
        }
        if (request.history.isNotEmpty()) {
            appendLine("\nPrevious turns:")
            request.history.takeLast(5).forEach { h ->
                appendLine("- Turn ${h.turn}: ${h.executedCommands.joinToString("; ")} -> ${h.outcome}")
            }
        }
        appendLine("\nInteractive UI elements (#N):")
        if (request.frame.elements.isEmpty()) {
            appendLine("(none detected — rely on screenshot coordinates)")
        } else {
            request.frame.elements.take(65).forEach { el ->
                appendLine(formatElement(el))
            }
        }
    }

    fun formatElement(el: UiElement): String {
        val flags = buildList {
            if (el.clickable) add("click")
            if (el.editable) add("edit")
            if (el.scrollable) add("scroll")
            if (el.focused) add("focused")
            if (el.isPassword) add("PASSWORD")
            if (el.inDialog) add("dialog")
        }.joinToString(",")
        val label = el.bestName().replace("\n", " ").take(72)
        val b = el.bounds
        return "#${el.id} [${el.role}] \"$label\" @(${b.centerX},${b.centerY} ${b.width}x${b.height}) {$flags}"
    }
}
