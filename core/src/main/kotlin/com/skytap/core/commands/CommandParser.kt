package com.skytap.core.commands

import com.skytap.core.model.UiElement

/**
 * Lenient incremental line parser for streamed model outputs.
 *
 * Accepts bullets (`-`, `*`, `1.`), backticks, markdown code fences, commas,
 * function-style calls (`tap(100, 200)`), smart quotes, and common desktop/mobile
 * verb aliases (`click` -> `tap`, `drag` -> `swipe`, `write` -> `type`).
 * Non-command prose lines are preserved in [prose] without aborting execution.
 */
class StreamingLineParser(
    private val validElementIds: Set<Int> = emptySet(),
    private val maxWidth: Int = 10_000,
    private val maxHeight: Int = 10_000
) {
    private val buffer = StringBuilder()
    private val _prose = mutableListOf<String>()
    private val _errors = mutableListOf<String>()

    val prose: List<String> get() = _prose
    val errors: List<String> get() = _errors

    /** Feed an incremental text chunk; returns every complete command parsed so far. */
    fun feed(chunk: String): List<MobileCommand> {
        if (chunk.isEmpty()) return emptyList()
        buffer.append(chunk)
        val out = mutableListOf<MobileCommand>()
        while (true) {
            val nl = buffer.indexOf('\n')
            if (nl < 0) break
            val line = buffer.substring(0, nl)
            buffer.delete(0, nl + 1)
            parseLine(line)?.let(out::add)
        }
        return out
    }

    /** Flush the trailing line once the stream finishes. */
    fun flush(): List<MobileCommand> {
        if (buffer.isEmpty()) return emptyList()
        val line = buffer.toString()
        buffer.clear()
        return listOfNotNull(parseLine(line))
    }

    fun parseLine(rawLine: String): MobileCommand? {
        val cleaned = cleanLine(rawLine)
        if (cleaned.isEmpty() || cleaned.startsWith("```") || cleaned.startsWith("//") || cleaned.startsWith("# ")) {
            return null
        }

        // Split verb and remainder (also handle function style like `tap(100, 200)`)
        val fnMatch = FUNCTION_STYLE.matchEntire(cleaned)
        val rawVerb: String
        val rest: String
        if (fnMatch != null) {
            rawVerb = fnMatch.groupValues[1].lowercase()
            rest = fnMatch.groupValues[2].trim()
        } else {
            val parts = cleaned.split(WHITESPACE, limit = 2)
            rawVerb = parts[0].lowercase()
            rest = parts.getOrElse(1) { "" }.trim()
        }

        val verb = VERB_ALIASES[rawVerb] ?: rawVerb
        if (verb !in KNOWN_VERBS) {
            _prose.add(cleaned)
            return null
        }
        if (verb in ZERO_ARG_VERBS && rest.isNotBlank()) {
            _prose.add(cleaned)
            return null
        }

        return try {
            parseVerb(verb, rest)
        } catch (e: IllegalArgumentException) {
            val safeLine = if (verb == "type") "$verb [REDACTED]" else cleaned
            _errors.add("Invalid line '$safeLine': ${e.message}")
            null
        }
    }

    private fun parseVerb(verb: String, rest: String): MobileCommand = when (verb) {
        "tap" -> {
            val el = parseElementPrefix(rest)
            if (el != null) {
                requireValidElement(el.first)
                MobileCommand.ElementPress(el.first)
            } else {
                val nums = parseInts(rest, 2)
                MobileCommand.Tap(clampX(nums[0]), clampY(nums[1]))
            }
        }
        "double_tap" -> {
            val nums = parseInts(rest, 2)
            MobileCommand.DoubleTap(clampX(nums[0]), clampY(nums[1]))
        }
        "long_press" -> {
            val el = parseElementPrefix(rest)
            if (el != null) {
                requireValidElement(el.first)
                MobileCommand.ElementLongPress(el.first)
            } else {
                val nums = parseInts(rest, 2, maxCount = 3)
                val dur = if (nums.size >= 3) nums[2].toLong().coerceIn(300L, 4_000L) else 650L
                MobileCommand.LongPress(clampX(nums[0]), clampY(nums[1]), dur)
            }
        }
        "press" -> {
            val el = parseElementPrefix(rest)
            if (el != null) {
                requireValidElement(el.first)
                MobileCommand.ElementPress(el.first)
            } else {
                val navVerb = rest.trim().lowercase().let { VERB_ALIASES[it] ?: it }
                NAV_ACTIONS[navVerb]?.let { MobileCommand.Nav(it) }
                    ?: throw IllegalArgumentException("press expects #N element id or nav verb")
            }
        }
        "focus" -> {
            val el = parseElementPrefix(rest)
                ?: throw IllegalArgumentException("focus expects #N element id")
            requireValidElement(el.first)
            MobileCommand.ElementFocus(el.first)
        }
        "swipe" -> {
            val nums = parseInts(rest, 4, maxCount = 5)
            val dur = if (nums.size >= 5) nums[4].toLong().coerceIn(80L, 3_000L) else 320L
            MobileCommand.Swipe(
                clampX(nums[0]), clampY(nums[1]),
                clampX(nums[2]), clampY(nums[3]),
                dur
            )
        }
        "scroll" -> {
            val el = parseElementPrefix(rest)
            if (el != null) {
                requireValidElement(el.first)
                val dirToken = el.second.split(ARG_SEPARATORS).firstOrNull { it.isNotBlank() } ?: "down"
                val dir = parseDirection(dirToken)
                MobileCommand.ElementScroll(el.first, dir)
            } else {
                val tokens = rest.split(ARG_SEPARATORS).filter { it.isNotBlank() }
                val dir = parseDirection(tokens.firstOrNull() ?: "down")
                val amount = tokens.getOrNull(1)?.toFloatOrNull()
                    ?.takeUnless { it.isNaN() }
                    ?.coerceIn(0.15f, 1.0f)
                    ?: 0.55f
                MobileCommand.Scroll(dir, amount)
            }
        }
        "type" -> {
            val el = parseElementPrefix(rest)
            if (el != null) {
                requireValidElement(el.first)
                val text = unquote(el.second).take(MAX_TYPE_CHARS)
                MobileCommand.ElementType(el.first, text)
            } else {
                val text = unquote(rest).take(MAX_TYPE_CHARS)
                MobileCommand.TypeText(text)
            }
        }
        "back" -> MobileCommand.Nav(MobileNavAction.BACK)
        "home" -> MobileCommand.Nav(MobileNavAction.HOME)
        "recents" -> MobileCommand.Nav(MobileNavAction.RECENTS)
        "notifications" -> MobileCommand.Nav(MobileNavAction.NOTIFICATIONS)
        "quick_settings" -> MobileCommand.Nav(MobileNavAction.QUICK_SETTINGS)
        "enter" -> MobileCommand.Nav(MobileNavAction.ENTER)
        "open" -> {
            val target = unquote(rest).trim().take(MAX_OPEN_CHARS)
            require(target.isNotEmpty()) { "open requires an app name or URL" }
            MobileCommand.OpenTarget(target)
        }
        "wait" -> {
            val nums = parseInts(rest, 1)
            MobileCommand.Wait(nums[0].toLong().coerceIn(50L, MAX_WAIT_MS))
        }
        "point" -> {
            val el = parseElementPrefix(rest)
            if (el != null) {
                requireValidElement(el.first)
                val label = if (el.second.isNotBlank()) unquote(el.second).take(MAX_LABEL_CHARS) else ""
                MobileCommand.ElementPoint(el.first, label)
            } else {
                val m = TWO_INTS_AND_REST.matchEntire(rest)
                    ?: throw IllegalArgumentException("point expects X Y [\"label\"] or #N [\"label\"]")
                val x = clampX(parseNumberToInt(m.groupValues[1]))
                val y = clampY(parseNumberToInt(m.groupValues[2]))
                val label = m.groupValues[3].trim().let { if (it.isNotEmpty()) unquote(it).take(MAX_LABEL_CHARS) else "" }
                MobileCommand.PointAt(x, y, label)
            }
        }
        "circle" -> {
            val nums = parseInts(rest, 2, maxCount = 3)
            val radius = if (nums.size >= 3) nums[2].coerceIn(16, 400) else 64
            MobileCommand.Circle(clampX(nums[0]), clampY(nums[1]), radius)
        }
        "highlight" -> {
            val nums = parseInts(rest, 4)
            val safeMaxW = maxWidth.coerceAtLeast(1)
            val safeMaxH = maxHeight.coerceAtLeast(1)
            MobileCommand.Highlight(
                clampX(nums[0]),
                clampY(nums[1]),
                nums[2].coerceIn(10.coerceAtMost(safeMaxW), safeMaxW),
                nums[3].coerceIn(10.coerceAtMost(safeMaxH), safeMaxH)
            )
        }
        "arrow" -> {
            val nums = parseInts(rest, 4)
            MobileCommand.Arrow(clampX(nums[0]), clampY(nums[1]), clampX(nums[2]), clampY(nums[3]))
        }
        "clear" -> MobileCommand.ClearOverlay
        "say" -> MobileCommand.Say(unquote(rest).take(MAX_SAY_CHARS))
        "done" -> MobileCommand.Done(unquote(rest).ifBlank { "Done" }.take(MAX_SAY_CHARS))
        else -> throw IllegalArgumentException("Unsupported verb: $verb")
    }

    private fun requireValidElement(id: Int) {
        if (validElementIds.isNotEmpty() && id !in validElementIds) {
            throw IllegalArgumentException("Unknown element #$id")
        }
        require(id in 1..MAX_ELEMENT_ID) { "Element #$id out of range" }
    }

    private fun clampX(x: Int): Int = x.coerceIn(0, maxWidth.coerceAtLeast(0))
    private fun clampY(y: Int): Int = y.coerceIn(0, maxHeight.coerceAtLeast(0))

    private fun parseElementPrefix(rest: String): Pair<Int, String>? {
        val m = ELEMENT_PREFIX.matchEntire(rest.trim()) ?: return null
        val id = m.groupValues[1].toIntOrNull() ?: return null
        return id to m.groupValues[2].trim()
    }

    private fun parseNumberToInt(token: String): Int {
        if (!token.contains('.')) {
            return token.toInt()
        }
        if (token.count { it == '.' } > 1) {
            throw IllegalArgumentException("Malformed number '$token'")
        }
        val d = token.toDoubleOrNull()
            ?: throw IllegalArgumentException("Invalid number '$token'")
        if (!d.isFinite() || d < Int.MIN_VALUE.toDouble() - 1.0 || d > Int.MAX_VALUE.toDouble() + 1.0) {
            throw IllegalArgumentException("Number out of Int range: '$token'")
        }
        val rounded = Math.round(d)
        if (rounded < Int.MIN_VALUE.toLong() || rounded > Int.MAX_VALUE.toLong()) {
            throw IllegalArgumentException("Number out of Int range: '$token'")
        }
        return rounded.toInt()
    }

    private fun parseInts(rest: String, minCount: Int, maxCount: Int = minCount): List<Int> {
        val nums = NUM_TOKEN.findAll(rest).map { parseNumberToInt(it.value) }.toList()
        require(nums.size >= minCount) { "Expected at least $minCount integers in '$rest'" }
        return nums.take(maxCount)
    }

    private fun parseDirection(token: String): ScrollDirection = when (token.trim().lowercase()) {
        "up" -> ScrollDirection.UP
        "down" -> ScrollDirection.DOWN
        "left" -> ScrollDirection.LEFT
        "right" -> ScrollDirection.RIGHT
        else -> throw IllegalArgumentException("Unknown scroll direction: $token")
    }

    companion object {
        const val MAX_WAIT_MS = 10_000L
        const val MAX_TYPE_CHARS = 2_000
        const val MAX_OPEN_CHARS = 200
        const val MAX_LABEL_CHARS = 120
        const val MAX_SAY_CHARS = 400
        const val MAX_ELEMENT_ID = 100_000

        private val WHITESPACE = Regex("\\s+")
        private val ARG_SEPARATORS = Regex("[,\\s]+")
        private val LEADING_BULLET = Regex("^\\s*(?:[-*•]+|\\d+[.)])\\s+")
        private val FUNCTION_STYLE = Regex("^([a-zA-Z_]+)\\((.*)\\)$")
        private val ELEMENT_PREFIX = Regex("^#(\\d{1,6})(?:[,\\s]+(.*))?$", RegexOption.DOT_MATCHES_ALL)
        private val NUM_TOKEN = Regex("-?\\d+(?:\\.\\d+)*")
        private val TWO_INTS_AND_REST = Regex("^(-?\\d+(?:\\.\\d+)?)[,\\s]+(-?\\d+(?:\\.\\d+)?)(?:[,\\s]+(.*))?$", RegexOption.DOT_MATCHES_ALL)

        private val ZERO_ARG_VERBS = setOf(
            "back", "home", "recents", "notifications", "quick_settings", "enter", "clear"
        )

        private val NAV_ACTIONS = mapOf(
            "back" to MobileNavAction.BACK,
            "home" to MobileNavAction.HOME,
            "recents" to MobileNavAction.RECENTS,
            "notifications" to MobileNavAction.NOTIFICATIONS,
            "quick_settings" to MobileNavAction.QUICK_SETTINGS,
            "enter" to MobileNavAction.ENTER
        )

        private val VERB_ALIASES = mapOf(
            "click" to "tap",
            "double" to "double_tap",
            "doubleclick" to "double_tap",
            "double_click" to "double_tap",
            "dblclick" to "double_tap",
            "longpress" to "long_press",
            "hold" to "long_press",
            "drag" to "swipe",
            "write" to "type",
            "input" to "type",
            "sleep" to "wait",
            "finish" to "done",
            "complete" to "done",
            "go_back" to "back",
            "go_home" to "home",
            "recent" to "recents",
            "launch" to "open"
        )

        private val KNOWN_VERBS = setOf(
            "tap", "double_tap", "long_press", "press", "focus",
            "swipe", "scroll", "type",
            "back", "home", "recents", "notifications", "quick_settings", "enter",
            "open", "wait",
            "point", "circle", "highlight", "arrow", "clear",
            "say", "done"
        )

        fun cleanLine(raw: String): String {
            var s = raw.trim('\r', '\n')
            // Normalize smart quotes
            s = s.replace('\u201C', '"').replace('\u201D', '"')
                .replace('\u2018', '\'').replace('\u2019', '\'')
            // Strip markdown list bullets / numbering before trimming trailing whitespace
            s = LEADING_BULLET.replace(s, "").trim()
            // Strip wrapping backticks
            if (s.length >= 2 && s.startsWith('`') && s.endsWith('`') && !s.startsWith("```")) {
                s = s.substring(1, s.length - 1).trim()
            }
            return s.trim()
        }

        fun unquote(raw: String): String {
            val s = raw.trim()
            if (s.length >= 2 && ((s.startsWith('"') && s.endsWith('"')) || (s.startsWith('\'') && s.endsWith('\'')))) {
                val inner = s.substring(1, s.length - 1)
                return buildString(inner.length) {
                    var i = 0
                    while (i < inner.length) {
                        val c = inner[i]
                        if (c == '\\' && i + 1 < inner.length) {
                            when (val next = inner[i + 1]) {
                                'n' -> append('\n')
                                't' -> append('\t')
                                '"' -> append('"')
                                '\'' -> append('\'')
                                '\\' -> append('\\')
                                else -> {
                                    append('\\')
                                    append(next)
                                }
                            }
                            i += 2
                        } else {
                            append(c)
                            i++
                        }
                    }
                }
            }
            return s
        }

        fun forElements(elements: List<UiElement>, width: Int, height: Int): StreamingLineParser =
            StreamingLineParser(
                validElementIds = elements.map { it.id }.toSet(),
                maxWidth = width.coerceAtLeast(1),
                maxHeight = height.coerceAtLeast(1)
            )
    }
}
