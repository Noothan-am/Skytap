package com.skytap.core.commands

import com.skytap.core.model.CoordinateSpace
import com.skytap.core.model.UiElement
import kotlin.math.abs
import kotlin.math.roundToInt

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
    private val maxHeight: Int = 10_000,
    private val coordinateSpace: CoordinateSpace = CoordinateSpace.PIXELS,
    private val imageWidth: Int = maxWidth,
    private val imageHeight: Int = maxHeight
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
            val safeLine = if (verb == "type" || verb == "note" || verb == "answer") "$verb [REDACTED]" else cleaned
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
                MobileCommand.Tap(mapX(nums[0]), mapY(nums[1]))
            }
        }
        "double_tap" -> {
            val el = parseElementPrefix(rest)
            if (el != null) {
                requireValidElement(el.first)
                MobileCommand.ElementDoubleTap(el.first)
            } else {
                val nums = parseInts(rest, 2)
                MobileCommand.DoubleTap(mapX(nums[0]), mapY(nums[1]))
            }
        }
        "long_press" -> {
            val el = parseElementPrefix(rest)
            if (el != null) {
                requireValidElement(el.first)
                MobileCommand.ElementLongPress(el.first)
            } else {
                val nums = parseInts(rest, 2, maxCount = 3)
                val dur = if (nums.size >= 3) nums[2].toLong().coerceIn(300L, 4_000L) else 650L
                MobileCommand.LongPress(mapX(nums[0]), mapY(nums[1]), dur)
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
                mapX(nums[0]), mapY(nums[1]),
                mapX(nums[2]), mapY(nums[3]),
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
                if (tokens.size == 4 && tokens.all { NUM_EXACT.matches(it) }) {
                    // Vision-LLM 4-number fallback: scroll X Y DX DY (DY > 0 scrolls down)
                    parseNumberToInt(tokens[0])
                    parseNumberToInt(tokens[1])
                    val dx = parseNumberToInt(tokens[2])
                    val dy = parseNumberToInt(tokens[3])
                    require(dx != 0 || dy != 0) { "scroll X Y DX DY requires non-zero DX or DY" }
                    val vertical = abs(dy) >= abs(dx)
                    val dir = if (vertical) {
                        if (dy > 0) ScrollDirection.DOWN else ScrollDirection.UP
                    } else {
                        if (dx > 0) ScrollDirection.RIGHT else ScrollDirection.LEFT
                    }
                    val mag = if (vertical) abs(dy) else abs(dx)
                    val fraction = if (mag <= 10) {
                        (mag * 15).coerceIn(25, 85) / 100f
                    } else {
                        val refDim = if (coordinateSpace == CoordinateSpace.NORM1000) {
                            1000f
                        } else {
                            val dim = if (vertical) {
                                if (imageHeight > 0) imageHeight else maxHeight
                            } else {
                                if (imageWidth > 0) imageWidth else maxWidth
                            }
                            dim.coerceAtLeast(1).toFloat()
                        }
                        (mag.toFloat() / refDim).coerceIn(0.15f, 1.0f)
                    }
                    MobileCommand.Scroll(dir, fraction)
                } else {
                    val dir = parseDirection(tokens.firstOrNull() ?: "down")
                    val amount = tokens.getOrNull(1)?.toFloatOrNull()
                        ?.takeUnless { it.isNaN() }
                        ?.coerceIn(0.15f, 1.0f)
                        ?: 0.55f
                    MobileCommand.Scroll(dir, amount)
                }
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
                MobileCommand.ElementPoint(el.first, optionalLabel(el.second))
            } else {
                val m = TWO_INTS_AND_REST.matchEntire(rest)
                    ?: throw IllegalArgumentException("point expects X Y [\"label\"] or #N [\"label\"]")
                val x = mapX(parseNumberToInt(m.groupValues[1]))
                val y = mapY(parseNumberToInt(m.groupValues[2]))
                MobileCommand.PointAt(x, y, optionalLabel(m.groupValues[3]))
            }
        }
        "circle" -> {
            val el = parseElementPrefix(rest)
            if (el != null) {
                requireValidElement(el.first)
                MobileCommand.ElementCircle(el.first, optionalLabel(el.second))
            } else {
                val m3 = THREE_INTS_AND_REST.matchEntire(rest)
                if (m3 != null) {
                    val x = mapX(parseNumberToInt(m3.groupValues[1]))
                    val y = mapY(parseNumberToInt(m3.groupValues[2]))
                    val radius = mapRadius(parseNumberToInt(m3.groupValues[3]))
                    MobileCommand.Circle(x, y, radius, optionalLabel(m3.groupValues[4]))
                } else {
                    val m2 = TWO_INTS_AND_REST.matchEntire(rest)
                        ?: throw IllegalArgumentException("circle expects X Y [R] [\"label\"] or #N [\"label\"]")
                    val x = mapX(parseNumberToInt(m2.groupValues[1]))
                    val y = mapY(parseNumberToInt(m2.groupValues[2]))
                    MobileCommand.Circle(x, y, 64, optionalLabel(m2.groupValues[3]))
                }
            }
        }
        "highlight" -> {
            val el = parseElementPrefix(rest)
            if (el != null) {
                requireValidElement(el.first)
                MobileCommand.ElementHighlight(el.first, optionalLabel(el.second))
            } else {
                val m = FOUR_INTS_AND_REST.matchEntire(rest)
                    ?: throw IllegalArgumentException("highlight expects X Y W H [\"label\"] or #N [\"label\"]")
                MobileCommand.Highlight(
                    mapX(parseNumberToInt(m.groupValues[1])),
                    mapY(parseNumberToInt(m.groupValues[2])),
                    mapW(parseNumberToInt(m.groupValues[3])),
                    mapH(parseNumberToInt(m.groupValues[4])),
                    optionalLabel(m.groupValues[5])
                )
            }
        }
        "box" -> {
            val el = parseElementPrefix(rest)
            if (el != null) {
                requireValidElement(el.first)
                MobileCommand.ElementBox(el.first, optionalLabel(el.second))
            } else {
                val m = FOUR_INTS_AND_REST.matchEntire(rest)
                    ?: throw IllegalArgumentException("box expects X Y W H [\"label\"] or #N [\"label\"]")
                MobileCommand.Highlight(
                    mapX(parseNumberToInt(m.groupValues[1])),
                    mapY(parseNumberToInt(m.groupValues[2])),
                    mapW(parseNumberToInt(m.groupValues[3])),
                    mapH(parseNumberToInt(m.groupValues[4])),
                    optionalLabel(m.groupValues[5])
                )
            }
        }
        "step" -> {
            val elMatch = STEP_ELEMENT.matchEntire(rest)
            if (elMatch != null) {
                val stepNum = parseStepNumber(elMatch.groupValues[1])
                val id = elMatch.groupValues[2].toInt()
                requireValidElement(id)
                MobileCommand.ElementStepBadge(stepNum, id, optionalLabel(elMatch.groupValues[3]))
            } else {
                val coordMatch = STEP_COORDS.matchEntire(rest)
                    ?: throw IllegalArgumentException("step expects K #N [\"label\"] or K X Y [\"label\"]")
                val stepNum = parseStepNumber(coordMatch.groupValues[1])
                val x = mapX(parseNumberToInt(coordMatch.groupValues[2]))
                val y = mapY(parseNumberToInt(coordMatch.groupValues[3]))
                MobileCommand.StepBadge(stepNum, x, y, optionalLabel(coordMatch.groupValues[4]))
            }
        }
        "arrow" -> {
            val nums = parseInts(rest, 4)
            MobileCommand.Arrow(mapX(nums[0]), mapY(nums[1]), mapX(nums[2]), mapY(nums[3]))
        }
        "clear" -> MobileCommand.ClearOverlay
        "note" -> {
            val text = unquote(rest).trim().take(MAX_NOTE_CHARS)
            require(text.isNotEmpty()) { "note requires text" }
            MobileCommand.Note(text)
        }
        "answer" -> {
            val text = unquote(rest).trim().take(MAX_ANSWER_CHARS)
            require(text.isNotEmpty()) { "answer requires text" }
            MobileCommand.Answer(text)
        }
        "say" -> MobileCommand.Say(unquote(rest).take(MAX_SAY_CHARS))
        "done" -> MobileCommand.Done(unquote(rest).ifBlank { "Done" }.take(MAX_SAY_CHARS))
        else -> throw IllegalArgumentException("Unsupported verb: $verb")
    }

    private fun optionalLabel(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.isNotEmpty()) unquote(trimmed).take(MAX_LABEL_CHARS) else ""
    }

    private fun parseStepNumber(token: String): Int {
        val k = token.toIntOrNull() ?: throw IllegalArgumentException("Invalid step number '$token'")
        require(k in 1..MAX_STEP_NUMBER) { "Step number $k out of range 1..$MAX_STEP_NUMBER" }
        return k
    }

    private fun requireValidElement(id: Int) {
        if (validElementIds.isNotEmpty() && id !in validElementIds) {
            throw IllegalArgumentException("Unknown element #$id")
        }
        require(id in 1..MAX_ELEMENT_ID) { "Element #$id out of range" }
    }

    private fun clampX(x: Int): Int = x.coerceIn(0, maxWidth.coerceAtLeast(0))
    private fun clampY(y: Int): Int = y.coerceIn(0, maxHeight.coerceAtLeast(0))

    private fun mapX(v: Int): Int {
        val screenW = maxWidth.coerceAtLeast(0)
        if (screenW == 0) return 0
        return when (coordinateSpace) {
            CoordinateSpace.NORM1000 -> {
                val clamped = v.coerceIn(0, 1000)
                ((clamped / 1000.0) * screenW).roundToInt().coerceIn(0, screenW)
            }
            CoordinateSpace.PIXELS -> {
                if (imageWidth > 0 && imageWidth != screenW) {
                    (v * screenW.toDouble() / imageWidth.toDouble()).roundToInt().coerceIn(0, screenW)
                } else {
                    clampX(v)
                }
            }
        }
    }

    private fun mapY(v: Int): Int {
        val screenH = maxHeight.coerceAtLeast(0)
        if (screenH == 0) return 0
        return when (coordinateSpace) {
            CoordinateSpace.NORM1000 -> {
                val clamped = v.coerceIn(0, 1000)
                ((clamped / 1000.0) * screenH).roundToInt().coerceIn(0, screenH)
            }
            CoordinateSpace.PIXELS -> {
                if (imageHeight > 0 && imageHeight != screenH) {
                    (v * screenH.toDouble() / imageHeight.toDouble()).roundToInt().coerceIn(0, screenH)
                } else {
                    clampY(v)
                }
            }
        }
    }

    private fun mapW(v: Int): Int {
        val safeMaxW = maxWidth.coerceAtLeast(1)
        val minW = 10.coerceAtMost(safeMaxW)
        val scaled = when (coordinateSpace) {
            CoordinateSpace.NORM1000 -> ((v.coerceIn(0, 1000) / 1000.0) * safeMaxW).roundToInt()
            CoordinateSpace.PIXELS -> {
                if (imageWidth > 0 && imageWidth != maxWidth && maxWidth > 0) {
                    (v * safeMaxW.toDouble() / imageWidth.toDouble()).roundToInt()
                } else {
                    v
                }
            }
        }
        return scaled.coerceIn(minW, safeMaxW)
    }

    private fun mapH(v: Int): Int {
        val safeMaxH = maxHeight.coerceAtLeast(1)
        val minH = 10.coerceAtMost(safeMaxH)
        val scaled = when (coordinateSpace) {
            CoordinateSpace.NORM1000 -> ((v.coerceIn(0, 1000) / 1000.0) * safeMaxH).roundToInt()
            CoordinateSpace.PIXELS -> {
                if (imageHeight > 0 && imageHeight != maxHeight && maxHeight > 0) {
                    (v * safeMaxH.toDouble() / imageHeight.toDouble()).roundToInt()
                } else {
                    v
                }
            }
        }
        return scaled.coerceIn(minH, safeMaxH)
    }

    private fun mapRadius(v: Int): Int {
        val screenW = maxWidth.coerceAtLeast(1)
        val screenH = maxHeight.coerceAtLeast(1)
        val scaled = when (coordinateSpace) {
            CoordinateSpace.NORM1000 -> {
                ((v.coerceIn(0, 1000) / 1000.0) * ((screenW + screenH) / 2.0)).roundToInt()
            }
            CoordinateSpace.PIXELS -> {
                if (imageWidth > 0 && imageHeight > 0 && (imageWidth != maxWidth || imageHeight != maxHeight) && maxWidth > 0 && maxHeight > 0) {
                    val scale = (screenW.toDouble() / imageWidth.toDouble() + screenH.toDouble() / imageHeight.toDouble()) / 2.0
                    (v * scale).roundToInt()
                } else {
                    v
                }
            }
        }
        return scaled.coerceIn(16, 400)
    }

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
        const val MAX_NOTE_CHARS = 500
        const val MAX_ANSWER_CHARS = 4_000
        const val MAX_STEP_NUMBER = 99
        const val MAX_ELEMENT_ID = 100_000

        private val WHITESPACE = Regex("\\s+")
        private val ARG_SEPARATORS = Regex("[,\\s]+")
        private val LEADING_BULLET = Regex("^\\s*(?:[-*•]+|\\d+[.)])\\s+")
        private val FUNCTION_STYLE = Regex("^([a-zA-Z_]+)\\((.*)\\)$")
        private val ELEMENT_PREFIX = Regex("^#(\\d{1,6})(?:[,\\s]+(.*))?$", RegexOption.DOT_MATCHES_ALL)
        private val NUM_TOKEN = Regex("-?\\d+(?:\\.\\d+)*")
        private val NUM_EXACT = Regex("^-?\\d+(?:\\.\\d+)*$")
        private val TWO_INTS_AND_REST = Regex("^(-?\\d+(?:\\.\\d+)*)[,\\s]+(-?\\d+(?:\\.\\d+)*)(?:[,\\s]+(.*))?$", RegexOption.DOT_MATCHES_ALL)
        private val THREE_INTS_AND_REST = Regex("^(-?\\d+(?:\\.\\d+)*)[,\\s]+(-?\\d+(?:\\.\\d+)*)[,\\s]+(-?\\d+(?:\\.\\d+)*)(?:[,\\s]+(.*))?$", RegexOption.DOT_MATCHES_ALL)
        private val FOUR_INTS_AND_REST = Regex("^(-?\\d+(?:\\.\\d+)*)[,\\s]+(-?\\d+(?:\\.\\d+)*)[,\\s]+(-?\\d+(?:\\.\\d+)*)[,\\s]+(-?\\d+(?:\\.\\d+)*)(?:[,\\s]+(.*))?$", RegexOption.DOT_MATCHES_ALL)
        private val STEP_ELEMENT = Regex("^(\\d{1,3})[,\\s]+#(\\d{1,6})(?:[,\\s]+(.*))?$", RegexOption.DOT_MATCHES_ALL)
        private val STEP_COORDS = Regex("^(\\d{1,3})[,\\s]+(-?\\d+(?:\\.\\d+)*)[,\\s]+(-?\\d+(?:\\.\\d+)*)(?:[,\\s]+(.*))?$", RegexOption.DOT_MATCHES_ALL)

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
            "point", "circle", "highlight", "box", "step", "arrow", "clear",
            "note", "answer", "say", "done"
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

        fun forElements(
            elements: List<UiElement>,
            width: Int,
            height: Int,
            coordinateSpace: CoordinateSpace = CoordinateSpace.PIXELS,
            imageWidth: Int = width,
            imageHeight: Int = height
        ): StreamingLineParser =
            StreamingLineParser(
                validElementIds = elements.map { it.id }.toSet(),
                maxWidth = width.coerceAtLeast(1),
                maxHeight = height.coerceAtLeast(1),
                coordinateSpace = coordinateSpace,
                imageWidth = imageWidth.coerceAtLeast(1),
                imageHeight = imageHeight.coerceAtLeast(1)
            )
    }
}
