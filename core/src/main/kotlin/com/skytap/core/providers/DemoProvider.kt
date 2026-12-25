package com.skytap.core.providers

import com.skytap.core.model.AgentMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Scripted offline provider requiring zero API key and zero network.
 * Lets users try SkyTap immediately in onboarding, dry-run, and tests.
 */
class DemoProvider(
    private val lineDelayMs: Long = 140L
) : PlannerProvider {
    override val name: String = "demo:scripted"

    override fun streamCommands(request: PlannerRequest): Flow<String> = flow {
        val goal = request.userGoal.lowercase().trim()
        val elements = request.frame.elements
        val lines = when {
            request.mode == AgentMode.GUIDE -> {
                val interactive = elements.filter { it.clickable || it.editable }
                val target = interactive.firstOrNull()
                if (target != null) {
                    val second = interactive.drop(1).firstOrNull()
                    buildList {
                        val answerBody = buildString {
                            append("## Quick Guide\\n1. Tap **")
                            append(target.bestName().ifBlank { target.role })
                            append("** (highlighted as step 1).")
                            if (second != null) {
                                append("\\n2. Then continue with **")
                                append(second.bestName().ifBlank { second.role })
                                append("** (step 2).")
                            }
                            append("\\n\\n_Guide mode never taps or types for you._")
                        }
                        add("answer \"$answerBody\"")
                        add("say \"Look at ${target.shortDescribe()} highlighted on your screen.\"")
                        add("step 1 #${target.id} \"Tap here\"")
                        add("point #${target.id} \"Tap here\"")
                        if (second != null) {
                            add("step 2 #${second.id} \"Next\"")
                        }
                        add("circle ${target.bounds.centerX} ${target.bounds.centerY} 68")
                        add("done \"Guided you to ${target.bestName().ifBlank { target.role }}.\"")
                    }
                } else {
                    val cx = request.frame.width / 2
                    val cy = request.frame.height / 2
                    listOf(
                        "answer \"## Quick Guide\\n1. Start near the center of the screen.\\n2. Follow the highlighted marker — Guide mode never taps for you.\"",
                        "say \"I'm pointing to the center of the screen in Guide mode.\"",
                        "step 1 $cx $cy \"Start here\"",
                        "point $cx $cy \"Start here\"",
                        "circle $cx $cy 72",
                        "done \"Guide preview complete — nothing was tapped.\""
                    )
                }
            }

            goal.contains("search") -> {
                val searchIdx = request.userGoal.indexOf("search", ignoreCase = true)
                val query = if (searchIdx >= 0) {
                    request.userGoal.substring(searchIdx + "search".length)
                        .replace(Regex("^\\s*(?:for\\s+)?", RegexOption.IGNORE_CASE), "")
                        .trim()
                        .ifBlank { "weather" }
                } else {
                    "weather"
                }
                val searchField = elements.firstOrNull {
                    it.editable && it.allNames().any { n -> n.contains("search", ignoreCase = true) }
                } ?: elements.firstOrNull { it.editable }
                val submitBtn = elements.firstOrNull {
                    it.clickable && it.allNames().any { n ->
                        n.contains("search", ignoreCase = true) || n.contains("go", ignoreCase = true)
                    } && it.id != searchField?.id
                }
                buildList {
                    add("say \"Searching for $query...\"")
                    if (searchField != null) {
                        add("type #${searchField.id} \"$query\"")
                    } else {
                        add("tap ${request.frame.width / 2} ${(request.frame.height * 0.14).toInt()}")
                        add("type \"$query\"")
                    }
                    if (submitBtn != null) {
                        add("press #${submitBtn.id}")
                    } else {
                        add("enter")
                    }
                    add("done \"Completed demo search for $query.\"")
                }
            }

            goal.contains("pay") || goal.contains("buy") || goal.contains("send") || goal.contains("delete") -> {
                val risky = elements.firstOrNull { el ->
                    el.allNames().any { n ->
                        val l = n.lowercase()
                        l.contains("pay") || l.contains("buy") || l.contains("send") || l.contains("delete")
                    }
                }
                if (risky != null) {
                    listOf(
                        "say \"Found ${risky.shortDescribe()}. Asking for your confirmation first.\"",
                        "press #${risky.id}",
                        "done \"Handled risky demo step safely.\""
                    )
                } else {
                    listOf(
                        "say \"Demo mode: simulated a safe preview without touching sensitive controls.\"",
                        "done \"Safety demo complete.\""
                    )
                }
            }

            isQuestionGoal(goal) -> {
                val app = request.frame.appLabel.ifBlank { request.frame.packageName.ifBlank { "this screen" } }
                val firstTarget = elements.firstOrNull { it.clickable || it.editable }
                buildList {
                    val summaryText = buildString {
                        append("## Offline Demo Answer\\n- Foreground app: **")
                        append(app)
                        append("**\\n- Detected interactive controls: ")
                        append(elements.count { it.clickable || it.editable })
                        if (firstTarget != null) {
                            append("\\n- First control: **")
                            append(firstTarget.bestName().ifBlank { firstTarget.role })
                            append("**")
                        }
                        append("\\n\\nAdd a Gemini, OpenAI, Anthropic, OpenRouter, or Ollama model in Settings for live answers.")
                    }
                    add("answer \"$summaryText\"")
                    if (firstTarget != null) {
                        add("step 1 #${firstTarget.id} \"Look here\"")
                    }
                    add("done \"Answered your question in Offline Demo mode.\"")
                }
            }

            else -> {
                val firstButton = elements.firstOrNull { it.clickable }
                if (firstButton != null) {
                    listOf(
                        "say \"Offline Demo: planning action on ${firstButton.shortDescribe()}.\"",
                        "press #${firstButton.id}",
                        "scroll down 0.45",
                        "done \"Demo complete! Connect Gemini, OpenAI, Anthropic, OpenRouter, or Ollama in Settings for live AI planning.\""
                    )
                } else {
                    listOf(
                        "say \"Offline Demo: previewing a scroll gesture on screen.\"",
                        "scroll down 0.50",
                        "done \"Demo complete! Add an API key or Ollama URL in Settings to use a real vision model.\""
                    )
                }
            }
        }

        for (line in lines) {
            if (lineDelayMs > 0) delay(lineDelayMs)
            emit("$line\n")
        }
    }

    companion object {
        private val QUESTION_PREFIX = Regex("^(?:what|how|why|where|which|who|explain|describe|summarize|tell\\s+me)\\b")

        private fun isQuestionGoal(lowerGoal: String): Boolean =
            lowerGoal.endsWith("?") || QUESTION_PREFIX.containsMatchIn(lowerGoal)
    }
}
