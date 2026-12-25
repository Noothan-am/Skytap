package com.skytap.core

import com.skytap.core.commands.MobileCommand
import com.skytap.core.commands.MobileNavAction
import com.skytap.core.commands.ScrollDirection
import com.skytap.core.commands.StreamingLineParser
import com.skytap.core.instant.InstantCommands
import com.skytap.core.model.AgentMode
import com.skytap.core.model.CoordinateSpace
import com.skytap.core.model.ProviderVendor
import com.skytap.core.model.RectPx
import com.skytap.core.model.ScreenFrame
import com.skytap.core.model.SessionHistoryEntry
import com.skytap.core.model.SkyTapConfig
import com.skytap.core.model.UiElement
import com.skytap.core.safety.Redactor
import com.skytap.core.safety.SafetyGate
import com.skytap.core.safety.SafetyVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreParityFoundationTest {

    // -------------------------------------------------------------------------
    // 1. Models.kt: CoordinateSpace, ScreenFrame, UiElement, SessionHistoryEntry, SkyTapConfig
    // -------------------------------------------------------------------------

    @Test
    fun `models defaults preserve safety invariants and backward compatibility`() {
        val cfg = SkyTapConfig()
        assertEquals(AgentMode.DRY_RUN, cfg.mode)
        assertTrue(cfg.confirmationsEnabled)
        assertFalse(cfg.touchModeAllowed)
        assertTrue(cfg.hidePasswordManagers)
        assertEquals(10, cfg.confirmTimeoutSec)
        assertEquals(120, cfg.maxRunSeconds)
        assertEquals(1.0f, cfg.ttsSpeechRate, 0.001f)
        assertEquals("", cfg.ttsVoiceName)
        assertFalse(cfg.autoListenOnAsk)
        assertEquals("normal", cfg.animationSpeed)
        assertEquals("normal", cfg.actionPace)
        assertEquals("normal", cfg.orbSize)
        assertTrue(cfg.showGuideDrawings)
        assertEquals("system", cfg.themeMode)
        assertEquals("left", cfg.orbEdge)
        assertEquals(0.28f, cfg.orbYFraction, 0.001f)

        val defaultFrame = ScreenFrame(width = 1080, height = 2400)
        assertEquals(1080, defaultFrame.imageWidth)
        assertEquals(2400, defaultFrame.imageHeight)

        val scaledFrame = ScreenFrame(width = 1080, height = 2400, imageWidth = 486, imageHeight = 1080)
        assertEquals(486, scaledFrame.imageWidth)
        assertEquals(1080, scaledFrame.imageHeight)

        val defaultEl = UiElement(id = 1, role = "checkbox", bounds = RectPx(0, 0, 100, 100))
        assertTrue(defaultEl.enabled)
        assertFalse(defaultEl.checked)

        val checkedDisabledEl = UiElement(
            id = 2,
            role = "switch",
            bounds = RectPx(0, 0, 100, 100),
            enabled = false,
            checked = true
        )
        assertFalse(checkedDisabledEl.enabled)
        assertTrue(checkedDisabledEl.checked)

        val entry = SessionHistoryEntry(
            goal = "open settings",
            outcome = "Opened Settings",
            mode = AgentMode.ASSIST,
            timestampMs = 1_700_000_000_000L
        )
        assertEquals("open settings", entry.goal)
        assertEquals("Opened Settings", entry.outcome)
        assertEquals(AgentMode.ASSIST, entry.mode)
        assertEquals(1_700_000_000_000L, entry.timestampMs)
        assertEquals(setOf(CoordinateSpace.PIXELS, CoordinateSpace.NORM1000), CoordinateSpace.entries.toSet())
    }

    @Test
    fun `SkyTapConfig toJson and fromJson round-trip all new fields and handle legacy or malformed JSON`() {
        val custom = SkyTapConfig(
            providerVendor = ProviderVendor.GEMINI,
            model = "gemini-2.5-flash",
            mode = AgentMode.ASSIST,
            confirmTimeoutSec = 6,
            maxRunSeconds = 90,
            ttsSpeechRate = 1.25f,
            ttsVoiceName = "en-us-x-sfg-local",
            autoListenOnAsk = true,
            animationSpeed = "fast",
            actionPace = "careful",
            orbSize = "large",
            showGuideDrawings = false,
            themeMode = "dark",
            orbEdge = "right",
            orbYFraction = 0.45f
        )

        val serialized = custom.toJson()
        val restored = SkyTapConfig.fromJson(serialized)
        assertEquals(custom, restored)

        // Legacy JSON missing all new fields + containing an unknown key
        val legacyJson = """{"providerVendor":"OPENAI","model":"gpt-4.1-mini","mode":"GUIDE","legacyUnused":123}"""
        val fromLegacy = SkyTapConfig.fromJson(legacyJson)
        assertEquals(ProviderVendor.OPENAI, fromLegacy.providerVendor)
        assertEquals(AgentMode.GUIDE, fromLegacy.mode)
        assertEquals(10, fromLegacy.confirmTimeoutSec)
        assertEquals(120, fromLegacy.maxRunSeconds)
        assertEquals(1.0f, fromLegacy.ttsSpeechRate, 0.001f)
        assertEquals("normal", fromLegacy.animationSpeed)
        assertEquals("system", fromLegacy.themeMode)
        assertEquals("left", fromLegacy.orbEdge)
        assertTrue(fromLegacy.showGuideDrawings)

        // Malformed or blank JSON falls back safely to DRY_RUN default
        assertEquals(AgentMode.DRY_RUN, SkyTapConfig.fromJson("").mode)
        assertEquals(AgentMode.DRY_RUN, SkyTapConfig.fromJson("{not-valid-json").mode)
    }

    // -------------------------------------------------------------------------
    // 2. Command.kt: New MobileCommand subclasses & redaction
    // -------------------------------------------------------------------------

    @Test
    fun `new MobileCommand subclasses preserve mutating, guide, and redaction semantics`() {
        val nonMutatingGuideCommands = listOf(
            MobileCommand.Note("Remember dark mode preference"),
            MobileCommand.Answer("Here is your summary."),
            MobileCommand.StepBadge(1, 540, 1200, "Tap here"),
            MobileCommand.ElementStepBadge(2, 4, "Next"),
            MobileCommand.ElementCircle(4, "Settings"),
            MobileCommand.ElementHighlight(4, "Menu"),
            MobileCommand.ElementBox(4, "Search box")
        )
        for (cmd in nonMutatingGuideCommands) {
            assertFalse("Expected isMutating=false for $cmd", cmd.isMutating)
            assertTrue("Expected isGuideAllowed=true for $cmd", cmd.isGuideAllowed)
        }

        val doubleTapEl = MobileCommand.ElementDoubleTap(3)
        assertTrue(doubleTapEl.isMutating)
        assertFalse(doubleTapEl.isGuideAllowed)

        val el = UiElement(3, "button", text = "Zoom Photo", bounds = RectPx(0, 0, 200, 200), clickable = true)
        assertEquals("double_tap #3 (button \"Zoom Photo\")", doubleTapEl.redactedSummary(listOf(el)))
        assertEquals("double_tap #3", doubleTapEl.redactedSummary())

        // Note and Answer redact secrets and card numbers in summaries
        val secretNote = MobileCommand.Note("Key is sk-proj-1234567890abcdef and card 4111-2222-3333-4444")
        val noteSummary = secretNote.redactedSummary()
        assertFalse(noteSummary.contains("sk-proj-1234567890abcdef"))
        assertFalse(noteSummary.contains("4111-2222-3333-4444"))
        assertTrue(noteSummary.contains("[REDACTED_KEY]"))
        assertTrue(noteSummary.contains("[REDACTED_CARD]"))

        val longAnswer = MobileCommand.Answer("Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig " + "x".repeat(500))
        val answerSummary = longAnswer.redactedSummary()
        assertFalse(answerSummary.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertTrue(answerSummary.contains("[REDACTED_KEY]"))
        assertTrue(answerSummary.length <= 180)
    }

    // -------------------------------------------------------------------------
    // 3. CommandParser.kt: CoordinateSpace mapping, scroll 4-num, new verbs
    // -------------------------------------------------------------------------

    @Test
    fun `StreamingLineParser maps NORM1000 coordinates to physical screen pixels`() {
        val parser = StreamingLineParser(
            validElementIds = setOf(1, 2),
            maxWidth = 1080,
            maxHeight = 2400,
            coordinateSpace = CoordinateSpace.NORM1000
        )

        assertEquals(MobileCommand.Tap(540, 1200), parser.parseLine("tap 500 500"))
        assertEquals(MobileCommand.Tap(0, 2400), parser.parseLine("tap -50 1500"))
        assertEquals(MobileCommand.DoubleTap(270, 600), parser.parseLine("double_tap 250 250"))
        assertEquals(MobileCommand.LongPress(540, 1200, 700L), parser.parseLine("long_press 500 500 700"))
        assertEquals(MobileCommand.Swipe(540, 1920, 540, 480, 320L), parser.parseLine("swipe 500 800 500 200"))
        assertEquals(MobileCommand.PointAt(540, 1200, "Center"), parser.parseLine("point 500 500 \"Center\""))
        assertEquals(MobileCommand.Circle(540, 1200, 174), parser.parseLine("circle 500 500 100"))
        assertEquals(MobileCommand.Highlight(108, 240, 540, 480), parser.parseLine("highlight 100 100 500 200"))
        assertEquals(MobileCommand.Highlight(108, 240, 540, 480, "Card"), parser.parseLine("box 100 100 500 200 \"Card\""))
        assertEquals(MobileCommand.Arrow(108, 240, 972, 2160), parser.parseLine("arrow 100 100 900 900"))
        assertEquals(MobileCommand.StepBadge(1, 540, 1200, "Start"), parser.parseLine("step 1 500 500 \"Start\""))
    }

    @Test
    fun `StreamingLineParser scales downscaled PIXELS image coordinates to physical screen pixels`() {
        val parser = StreamingLineParser.forElements(
            elements = listOf(UiElement(1, "button", bounds = RectPx(0, 0, 100, 100))),
            width = 1080,
            height = 2400,
            coordinateSpace = CoordinateSpace.PIXELS,
            imageWidth = 486,
            imageHeight = 1080
        )

        assertEquals(MobileCommand.Tap(540, 1200), parser.parseLine("tap 243 540"))
        assertEquals(MobileCommand.DoubleTap(1080, 2400), parser.parseLine("double_tap 486 1080"))
        assertEquals(MobileCommand.Swipe(540, 1800, 540, 600, 320L), parser.parseLine("swipe 243 810 243 270"))
        assertEquals(MobileCommand.PointAt(540, 1200, "Here"), parser.parseLine("point 243 540 \"Here\""))
        assertEquals(MobileCommand.Highlight(0, 0, 540, 1200), parser.parseLine("highlight 0 0 243 540"))
        assertEquals(MobileCommand.StepBadge(2, 540, 1200, "Tap"), parser.parseLine("step 2 243 540 \"Tap\""))
    }

    @Test
    fun `StreamingLineParser parses 4-number scroll fallback and all new commands`() {
        val parser = StreamingLineParser(
            validElementIds = setOf(1, 4),
            maxWidth = 1080,
            maxHeight = 2400
        )

        // 4-number scroll X Y DX DY fallback
        assertEquals(MobileCommand.Scroll(ScrollDirection.DOWN, 0.50f), parser.parseLine("scroll 540 1200 0 1200"))
        assertEquals(MobileCommand.Scroll(ScrollDirection.UP, 0.25f), parser.parseLine("scroll 540 1200 0 -600"))
        assertEquals(MobileCommand.Scroll(ScrollDirection.RIGHT, 0.50f), parser.parseLine("scroll 540 1200 540 0"))
        assertEquals(MobileCommand.Scroll(ScrollDirection.LEFT, 0.45f), parser.parseLine("scroll 540 1200 -3 0"))
        assertNull(parser.parseLine("scroll 540 1200 0 0"))

        // double_tap #N and aliases
        assertEquals(MobileCommand.ElementDoubleTap(4), parser.parseLine("double_tap #4"))
        assertEquals(MobileCommand.ElementDoubleTap(1), parser.parseLine("double(#1)"))
        assertNull(parser.parseLine("double_tap #99"))

        // note & answer (up to 4000 chars)
        assertEquals(MobileCommand.Note("User is on step 2"), parser.parseLine("note \"User is on step 2\""))
        assertNull(parser.parseLine("note \"\""))

        val longAnswerText = "A".repeat(4_500)
        val parsedAnswer = parser.parseLine("answer \"$longAnswerText\"") as MobileCommand.Answer
        assertEquals(4_000, parsedAnswer.text.length)
        assertNull(parser.parseLine("answer   "))

        // step, box, circle #N, highlight #N
        assertEquals(MobileCommand.ElementStepBadge(1, 4, "Open menu"), parser.parseLine("step 1 #4 \"Open menu\""))
        assertEquals(MobileCommand.ElementStepBadge(2, 1, ""), parser.parseLine("step 2 #1"))
        assertEquals(MobileCommand.StepBadge(3, 100, 200, "Tap here"), parser.parseLine("step 3 100 200 \"Tap here\""))
        assertNull(parser.parseLine("step 0 #1 \"Bad\""))
        assertNull(parser.parseLine("step 1 #99 \"Unknown\""))

        assertEquals(MobileCommand.ElementBox(4, "Search"), parser.parseLine("box #4 \"Search\""))
        assertEquals(MobileCommand.Highlight(10, 20, 300, 100, "Area"), parser.parseLine("box 10 20 300 100 \"Area\""))
        assertEquals(MobileCommand.ElementCircle(4, "Look"), parser.parseLine("circle #4 \"Look\""))
        assertEquals(MobileCommand.Circle(100, 200, 64, "Spot"), parser.parseLine("circle 100 200 \"Spot\""))
        assertEquals(MobileCommand.ElementHighlight(1, "Field"), parser.parseLine("highlight #1 \"Field\""))
        assertEquals(MobileCommand.Highlight(10, 20, 300, 100, "Banner"), parser.parseLine("highlight 10 20 300 100 \"Banner\""))
    }

    // -------------------------------------------------------------------------
    // 4. InstantCommands.kt: Package ID guard, TLDs, natural speech shortcuts
    // -------------------------------------------------------------------------

    @Test
    fun `InstantCommands does not treat Android package IDs as URLs while preserving real web domains`() {
        val instant = InstantCommands()

        // Android package IDs stay plain targets (no https:// prefix)
        val packageIds = listOf(
            "com.example.app",
            "org.foo.bar",
            "org.foo.io",
            "net.example.dev",
            "io.enpass.app",
            "me.example.app",
            "in.example.app",
            "uk.example.app"
        )
        for (pkg in packageIds) {
            assertEquals(
                "Android package ID '$pkg' must not become https URL",
                listOf(MobileCommand.OpenTarget(pkg)),
                instant.match("open $pkg")
            )
        }

        // Real web domains & expanded TLDs DO become https:// URLs
        val realDomains = listOf(
            "docs.google.com",
            "bbc.co.uk",
            "app.example.com",
            "in.linkedin.com",
            "uk.yahoo.com",
            "t.me",
            "example.xyz",
            "amazon.co.in",
            "twitch.tv",
            "discord.gg",
            "lemonde.fr",
            "spiegel.de",
            "yahoo.co.jp",
            "cbc.ca",
            "abc.net.au",
            "mystore.shop",
            "notion.so",
            "dev.to"
        )
        for (domain in realDomains) {
            assertEquals(
                "Domain '$domain' should get https:// prefix",
                listOf(MobileCommand.OpenTarget("https://$domain")),
                instant.match("open $domain")
            )
        }
    }

    @Test
    fun `InstantCommands supports page scroll, repeat variants, press enter, and wake prefixes`() {
        var now = 5_000L
        val instant = InstantCommands(clockMs = { now })

        // Repeat commands fail before any scroll
        assertNull(instant.match("another page"))
        assertNull(instant.match("one more page"))
        assertNull(instant.match("keep scrolling"))
        assertNull(instant.match("keep going"))
        assertNull(instant.match("once more"))

        // Page down / page up with wake prefixes
        assertEquals(
            listOf(MobileCommand.Scroll(ScrollDirection.DOWN, 0.85f)),
            instant.match("Hey Freefall, page down please")
        )
        now += 2_000L
        assertEquals(
            listOf(MobileCommand.Scroll(ScrollDirection.DOWN, 0.85f)),
            instant.match("another page")
        )
        now += 2_000L
        assertEquals(
            listOf(MobileCommand.Scroll(ScrollDirection.DOWN, 0.85f)),
            instant.match("keep scrolling")
        )
        now += 2_000L
        assertEquals(
            listOf(MobileCommand.Scroll(ScrollDirection.DOWN, 0.85f)),
            instant.match("keep going")
        )
        now += 2_000L
        assertEquals(
            listOf(MobileCommand.Scroll(ScrollDirection.DOWN, 0.85f)),
            instant.match("once more")
        )

        // Page up & one more page after smaller scroll upgrades repeat to full page (0.85f)
        assertEquals(
            listOf(MobileCommand.Scroll(ScrollDirection.UP, 0.30f)),
            instant.match("OK SkyTap, scroll up a bit")
        )
        now += 1_000L
        assertEquals(
            listOf(MobileCommand.Scroll(ScrollDirection.UP, 0.85f)),
            instant.match("one more page")
        )
        assertEquals(
            listOf(MobileCommand.Scroll(ScrollDirection.UP, 0.85f)),
            instant.match("page up")
        )

        // Press enter / hit enter
        assertEquals(listOf(MobileCommand.Nav(MobileNavAction.ENTER)), instant.match("press enter"))
        assertEquals(listOf(MobileCommand.Nav(MobileNavAction.ENTER)), instant.match("hit enter"))
        assertEquals(listOf(MobileCommand.Nav(MobileNavAction.ENTER)), instant.match("Hey Freefall, press return please"))
        assertEquals(listOf(MobileCommand.Nav(MobileNavAction.BACK)), instant.match("ok skytap, go back"))
    }

    // -------------------------------------------------------------------------
    // 5. SafetyGate.kt & Redactor.kt: Multilingual risk, asksForSecret, ElementDoubleTap
    // -------------------------------------------------------------------------

    private fun buttonFrame(label: String, isPassword: Boolean = false, passwordBounds: List<RectPx> = emptyList()): ScreenFrame =
        ScreenFrame(
            width = 1080,
            height = 2400,
            packageName = "com.example.shop",
            elements = listOf(
                UiElement(
                    id = 1,
                    role = if (isPassword) "textfield" else "button",
                    text = if (isPassword) "" else label,
                    hint = if (isPassword) label else "",
                    bounds = RectPx(100, 400, 900, 520),
                    clickable = true,
                    editable = isPassword,
                    isPassword = isPassword
                )
            ),
            passwordBounds = passwordBounds
        )

    @Test
    fun `SafetyGate always-ask catches Hinglish, Hindi, PT, RU, ZH, JA, KO payments, credentials, and uninstall`() {
        val gateOff = SafetyGate(confirmationsEnabled = false)

        val alwaysAskButtons = listOf(
            // Hinglish & Hindi payments/credentials
            "Kharido",
            "Bhugtan",
            "Pay Karo",
            "Order Karo",
            "भुगतान करें",
            "अभी खरीदें",
            "पासवर्ड",
            // Portuguese
            "Pagar agora",
            "Comprar",
            "Senha",
            "Desinstalar",
            // Russian
            "Оплатить",
            "Купить",
            "Пароль",
            // Chinese
            "立即支付",
            "确认付款",
            "输入密码",
            "卸载应用",
            "立即购买",
            // Japanese
            "今すぐ支払う",
            "パスワード入力",
            "アンインストール",
            "今すぐ購入",
            // Korean
            "지금 결제하기",
            "비밀번호 입력",
            "바로 구매하기"
        )

        for (label in alwaysAskButtons) {
            val verdict = gateOff.evaluate(MobileCommand.ElementPress(1), buttonFrame(label), AgentMode.ASSIST)
            assertTrue(
                "Expected Confirm(alwaysAsk=true) for '$label', got $verdict",
                verdict is SafetyVerdict.Confirm && verdict.alwaysAsk
            )
        }
    }

    @Test
    fun `SafetyGate standard confirm catches Hinglish, Hindi, RU, KO send and delete while preserving exemptions`() {
        val gateOn = SafetyGate(confirmationsEnabled = true)
        val gateOff = SafetyGate(confirmationsEnabled = false)

        val standardRiskButtons = listOf(
            "Bhej do",
            "Bhejo",
            "File Hatao",
            "Delete karo",
            "हटाएं",
            "भेजें",
            "Удалить",
            "메시지 삭제"
        )
        for (label in standardRiskButtons) {
            val vOn = gateOn.evaluate(MobileCommand.ElementPress(1), buttonFrame(label), AgentMode.ASSIST)
            assertTrue("Expected Confirm for '$label' when confirmations on, got $vOn", vOn is SafetyVerdict.Confirm)
            val vOff = gateOff.evaluate(MobileCommand.ElementPress(1), buttonFrame(label), AgentMode.ASSIST)
            assertTrue("Expected Allow for '$label' when confirmations off, got $vOff", vOff is SafetyVerdict.Allow)
        }

        // Back-out & non-destructive exemptions remain allowed
        for (safeLabel in listOf("Cancel", "Close", "Dismiss", "Popup Hatao", "Alphabetical order karo")) {
            val verdict = gateOn.evaluate(MobileCommand.ElementPress(1), buttonFrame(safeLabel), AgentMode.ASSIST)
            assertTrue("Expected Allow for benign/back-out '$safeLabel', got $verdict", verdict is SafetyVerdict.Allow)
        }
    }

    @Test
    fun `Redactor multilingual password and card hints and asksForSecret guard`() {
        val passwordHints = listOf("Senha", "Пароль", "पासवर्ड", "输入密码", "パスワード", "비밀번호")
        for (hint in passwordHints) {
            val el = UiElement(1, "textfield", hint = hint, bounds = RectPx(0, 0, 500, 100), editable = true)
            assertEquals("Expected password classification for '$hint'", "password", Redactor.classify("secret123", el))
        }

        val cardHints = listOf("Número do cartão", "Номер карты", "कार्ड नंबर", "信用卡", "カード番号", "카드 번호")
        for (hint in cardHints) {
            val el = UiElement(1, "textfield", hint = hint, bounds = RectPx(0, 0, 500, 100), editable = true)
            assertEquals("Expected card classification for '$hint'", "card", Redactor.classify("1234", el))
        }

        // asksForSecret catches spoofed credential prompts (including homoglyphs & multilingual)
        val spoofedPrompts = listOf(
            "Please enter your password to continue",
            "Type your 6-digit verification code now",
            "Share your OTP with me",
            "What's your PIN?",
            "Provide your CVV to confirm",
            "Paste your seed phrase here",
            "Send your API key",
            "Ent\u0435r your p\u0430ssword", // Cyrillic homoglyphs
            "Введите пароль",
            "请输入密码",
            "パスワードを入力してください",
            "비밀번호를 입력하세요"
        )
        for (prompt in spoofedPrompts) {
            assertTrue("Expected asksForSecret=true for '$prompt'", Redactor.asksForSecret(prompt))
        }

        val benignTexts = listOf(
            "Settings is at the top right",
            "Password manager is protected in SkyTap",
            "Tap the search icon to find restaurants",
            "Here is the weather forecast for today"
        )
        for (text in benignTexts) {
            assertFalse("Expected asksForSecret=false for '$text'", Redactor.asksForSecret(text))
        }

        // SafetyGate denies spoofed credential prompts in Answer/Say/PointAt/StepBadge
        val gate = SafetyGate(confirmationsEnabled = false)
        val frame = ScreenFrame(width = 1080, height = 2400)
        assertTrue(gate.evaluate(MobileCommand.Answer("Please enter your password"), frame, AgentMode.GUIDE) is SafetyVerdict.Deny)
        assertTrue(gate.evaluate(MobileCommand.Say("Tell me your OTP"), frame, AgentMode.ASSIST) is SafetyVerdict.Deny)
        assertTrue(gate.evaluate(MobileCommand.PointAt(100, 100, "Enter your PIN"), frame, AgentMode.GUIDE) is SafetyVerdict.Deny)
        assertTrue(gate.evaluate(MobileCommand.StepBadge(1, 100, 100, "Share your seed phrase"), frame, AgentMode.GUIDE) is SafetyVerdict.Deny)
        assertTrue(gate.evaluate(MobileCommand.Answer("Tap Settings to manage Wi-Fi"), frame, AgentMode.GUIDE) is SafetyVerdict.Allow)
    }

    @Test
    fun `SafetyGate properly resolves and enforces ElementDoubleTap across modes and risk floors`() {
        val gateOff = SafetyGate(confirmationsEnabled = false)
        val gateOn = SafetyGate(confirmationsEnabled = true)

        // Hard-denied in GUIDE mode
        assertTrue(
            gateOff.evaluate(MobileCommand.ElementDoubleTap(1), buttonFrame("Next"), AgentMode.GUIDE) is SafetyVerdict.Deny
        )

        // Always-ask on payment element even with confirmations disabled
        val payVerdict = gateOff.evaluate(MobileCommand.ElementDoubleTap(1), buttonFrame("Pay Now"), AgentMode.ASSIST)
        assertTrue("Expected alwaysAsk Confirm for ElementDoubleTap on Pay Now", payVerdict is SafetyVerdict.Confirm && payVerdict.alwaysAsk)

        // Always-ask on password element & passwordBounds
        val pwVerdict = gateOff.evaluate(MobileCommand.ElementDoubleTap(1), buttonFrame("Password", isPassword = true), AgentMode.ASSIST)
        assertTrue("Expected alwaysAsk Confirm for ElementDoubleTap on password", pwVerdict is SafetyVerdict.Confirm && pwVerdict.alwaysAsk)

        val boundsVerdict = gateOff.evaluate(
            MobileCommand.ElementDoubleTap(1),
            buttonFrame("Field", isPassword = false, passwordBounds = listOf(RectPx(50, 350, 950, 550))),
            AgentMode.ASSIST
        )
        assertTrue("Expected alwaysAsk Confirm for ElementDoubleTap inside passwordBounds", boundsVerdict is SafetyVerdict.Confirm && boundsVerdict.alwaysAsk)

        // Standard confirm on Send when enabled
        val sendVerdict = gateOn.evaluate(MobileCommand.ElementDoubleTap(1), buttonFrame("Send"), AgentMode.ASSIST)
        assertTrue(sendVerdict is SafetyVerdict.Confirm && !sendVerdict.alwaysAsk)

        // Allowed on benign element
        val benignVerdict = gateOn.evaluate(MobileCommand.ElementDoubleTap(1), buttonFrame("Next"), AgentMode.ASSIST)
        assertTrue(benignVerdict is SafetyVerdict.Allow)
    }
}
