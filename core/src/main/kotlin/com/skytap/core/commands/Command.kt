package com.skytap.core.commands

import com.skytap.core.model.UiElement
import com.skytap.core.safety.Redactor

enum class ScrollDirection { UP, DOWN, LEFT, RIGHT }

enum class MobileNavAction { BACK, HOME, RECENTS, NOTIFICATIONS, QUICK_SETTINGS, ENTER }

/**
 * Mobile command grammar — one command per line, executed as soon as its newline arrives.
 */
sealed class MobileCommand {
    abstract val isMutating: Boolean
    abstract val isGuideAllowed: Boolean

    data class Tap(val x: Int, val y: Int) : MobileCommand() {
        override val isMutating = true
        override val isGuideAllowed = false
    }

    data class DoubleTap(val x: Int, val y: Int) : MobileCommand() {
        override val isMutating = true
        override val isGuideAllowed = false
    }

    data class LongPress(val x: Int, val y: Int, val durationMs: Long = 650L) : MobileCommand() {
        override val isMutating = true
        override val isGuideAllowed = false
    }

    data class Swipe(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val durationMs: Long = 320L
    ) : MobileCommand() {
        override val isMutating = true
        override val isGuideAllowed = false
    }

    data class Scroll(
        val direction: ScrollDirection,
        val amountFraction: Float = 0.55f
    ) : MobileCommand() {
        override val isMutating = true
        override val isGuideAllowed = false
    }

    data class TypeText(val text: String) : MobileCommand() {
        override val isMutating = true
        override val isGuideAllowed = false
    }

    data class ElementPress(val elementId: Int) : MobileCommand() {
        override val isMutating = true
        override val isGuideAllowed = false
    }

    data class ElementDoubleTap(val elementId: Int) : MobileCommand() {
        override val isMutating = true
        override val isGuideAllowed = false
    }

    data class ElementLongPress(val elementId: Int) : MobileCommand() {
        override val isMutating = true
        override val isGuideAllowed = false
    }

    data class ElementType(val elementId: Int, val text: String) : MobileCommand() {
        override val isMutating = true
        override val isGuideAllowed = false
    }

    data class ElementFocus(val elementId: Int) : MobileCommand() {
        override val isMutating = true
        override val isGuideAllowed = false
    }

    data class ElementScroll(val elementId: Int, val direction: ScrollDirection) : MobileCommand() {
        override val isMutating = true
        override val isGuideAllowed = false
    }

    data class Nav(val action: MobileNavAction) : MobileCommand() {
        override val isMutating = true
        override val isGuideAllowed = false
    }

    data class OpenTarget(val target: String) : MobileCommand() {
        override val isMutating = true
        override val isGuideAllowed = false
    }

    data class Wait(val ms: Long) : MobileCommand() {
        override val isMutating = false
        override val isGuideAllowed = true
    }

    // Guide / overlay-only visual commands (never inject touch or keyboard input)
    data class PointAt(val x: Int, val y: Int, val label: String = "") : MobileCommand() {
        override val isMutating = false
        override val isGuideAllowed = true
    }

    data class ElementPoint(val elementId: Int, val label: String = "") : MobileCommand() {
        override val isMutating = false
        override val isGuideAllowed = true
    }

    data class Circle(val x: Int, val y: Int, val radius: Int, val label: String = "") : MobileCommand() {
        override val isMutating = false
        override val isGuideAllowed = true
    }

    data class ElementCircle(val elementId: Int, val label: String = "") : MobileCommand() {
        override val isMutating = false
        override val isGuideAllowed = true
    }

    data class Highlight(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val label: String = ""
    ) : MobileCommand() {
        override val isMutating = false
        override val isGuideAllowed = true
    }

    data class ElementHighlight(val elementId: Int, val label: String = "") : MobileCommand() {
        override val isMutating = false
        override val isGuideAllowed = true
    }

    data class ElementBox(val elementId: Int, val label: String = "") : MobileCommand() {
        override val isMutating = false
        override val isGuideAllowed = true
    }

    data class StepBadge(val step: Int, val x: Int, val y: Int, val label: String = "") : MobileCommand() {
        override val isMutating = false
        override val isGuideAllowed = true
    }

    data class ElementStepBadge(val step: Int, val elementId: Int, val label: String = "") : MobileCommand() {
        override val isMutating = false
        override val isGuideAllowed = true
    }

    data class Arrow(val x1: Int, val y1: Int, val x2: Int, val y2: Int) : MobileCommand() {
        override val isMutating = false
        override val isGuideAllowed = true
    }

    data object ClearOverlay : MobileCommand() {
        override val isMutating = false
        override val isGuideAllowed = true
    }

    data class Note(val text: String) : MobileCommand() {
        override val isMutating = false
        override val isGuideAllowed = true
    }

    data class Answer(val text: String) : MobileCommand() {
        override val isMutating = false
        override val isGuideAllowed = true
    }

    data class Say(val text: String) : MobileCommand() {
        override val isMutating = false
        override val isGuideAllowed = true
    }

    data class Done(val summary: String) : MobileCommand() {
        override val isMutating = false
        override val isGuideAllowed = true
    }

    /**
     * Human-safe, redacted command description for logs, UI feeds, and confirmation pills.
     * Typed text is NEVER included in plaintext.
     */
    fun redactedSummary(elements: List<UiElement> = emptyList()): String = when (this) {
        is Tap -> "tap $x $y"
        is DoubleTap -> "double_tap $x $y"
        is LongPress -> "long_press $x $y (${durationMs}ms)"
        is Swipe -> "swipe ($x1,$y1) -> ($x2,$y2)"
        is Scroll -> "scroll ${direction.name.lowercase()} (${(amountFraction * 100).toInt()}%)"
        is TypeText -> {
            val focused = elements.firstOrNull { it.focused }
            "type ${Redactor.redactTypedText(text, focused)}"
        }
        is ElementPress -> {
            val el = elements.firstOrNull { it.id == elementId }
            if (el != null) "press #$elementId (${el.shortDescribe()})" else "press #$elementId"
        }
        is ElementDoubleTap -> {
            val el = elements.firstOrNull { it.id == elementId }
            if (el != null) "double_tap #$elementId (${el.shortDescribe()})" else "double_tap #$elementId"
        }
        is ElementLongPress -> {
            val el = elements.firstOrNull { it.id == elementId }
            if (el != null) "long_press #$elementId (${el.shortDescribe()})" else "long_press #$elementId"
        }
        is ElementType -> {
            val el = elements.firstOrNull { it.id == elementId }
            val redacted = Redactor.redactTypedText(text, el)
            if (el != null) "type #$elementId (${el.shortDescribe()}) $redacted" else "type #$elementId $redacted"
        }
        is ElementFocus -> {
            val el = elements.firstOrNull { it.id == elementId }
            if (el != null) "focus #$elementId (${el.shortDescribe()})" else "focus #$elementId"
        }
        is ElementScroll -> "scroll #$elementId ${direction.name.lowercase()}"
        is Nav -> action.name.lowercase()
        is OpenTarget -> "open \"${Redactor.scrubError(target)}\""
        is Wait -> "wait ${ms}ms"
        is PointAt -> if (label.isNotBlank()) "point $x $y \"$label\"" else "point $x $y"
        is ElementPoint -> if (label.isNotBlank()) "point #$elementId \"$label\"" else "point #$elementId"
        is Circle -> if (label.isNotBlank()) "circle $x $y r=$radius \"$label\"" else "circle $x $y r=$radius"
        is ElementCircle -> if (label.isNotBlank()) "circle #$elementId \"$label\"" else "circle #$elementId"
        is Highlight -> if (label.isNotBlank()) "highlight $x $y ${width}x${height} \"$label\"" else "highlight $x $y ${width}x${height}"
        is ElementHighlight -> if (label.isNotBlank()) "highlight #$elementId \"$label\"" else "highlight #$elementId"
        is ElementBox -> if (label.isNotBlank()) "box #$elementId \"$label\"" else "box #$elementId"
        is StepBadge -> if (label.isNotBlank()) "step $step $x $y \"$label\"" else "step $step $x $y"
        is ElementStepBadge -> if (label.isNotBlank()) "step $step #$elementId \"$label\"" else "step $step #$elementId"
        is Arrow -> "arrow ($x1,$y1) -> ($x2,$y2)"
        is ClearOverlay -> "clear"
        is Note -> {
            val safe = Redactor.redactFreeText(text).replace('\n', ' ').trim().take(160)
            "note \"$safe\""
        }
        is Answer -> {
            val safe = Redactor.redactFreeText(text).replace('\n', ' ').trim().take(160)
            "answer \"$safe\""
        }
        is Say -> "say \"$text\""
        is Done -> "done \"$summary\""
    }
}
