package com.skytap.core

import com.skytap.core.commands.MobileCommand
import com.skytap.core.commands.MobileNavAction
import com.skytap.core.commands.ScrollDirection
import com.skytap.core.instant.InstantCommands
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InstantCommandsEdgeTest {

    // -------------------------------------------------------------------------
    // 1. Case sensitivity & polite prefixes / suffixes / punctuation
    // -------------------------------------------------------------------------

    @Test
    fun `case insensitivity and stacked polite prefixes and suffixes`() {
        val instant = InstantCommands()

        assertEquals(listOf(MobileCommand.Nav(MobileNavAction.BACK)), instant.match("GO BACK"))
        assertEquals(listOf(MobileCommand.Nav(MobileNavAction.BACK)), instant.match("  Hey SkyTap, PLEASE go back please!!  "))
        assertEquals(listOf(MobileCommand.Nav(MobileNavAction.HOME)), instant.match("SKYTAP, CAN YOU GO TO HOME SCREEN PLEASE."))
        assertEquals(listOf(MobileCommand.Nav(MobileNavAction.RECENTS)), instant.match("Could You Show Recent Apps please"))
        assertEquals(listOf(MobileCommand.Nav(MobileNavAction.NOTIFICATIONS)), instant.match("PULL DOWN THE NOTIFICATION SHADE!"))
        assertEquals(listOf(MobileCommand.Nav(MobileNavAction.QUICK_SETTINGS)), instant.match("Open The Quick Settings..."))

        // Open preserves target casing while matching verb case-insensitively
        assertEquals(listOf(MobileCommand.OpenTarget("YouTube")), instant.match("LAUNCH YouTube APP"))
        assertEquals(listOf(MobileCommand.OpenTarget("WhatsApp")), instant.match("Hey SkyTap, open the WhatsApp app please!"))

        // Type preserves payload casing
        assertEquals(listOf(MobileCommand.TypeText("Hello World")), instant.match("TYPE \"Hello World\""))
        assertEquals(listOf(MobileCommand.TypeText("Hello World")), instant.match("Hey SkyTap, type 'Hello World' please!"))
    }

    @Test
    fun `empty whitespace and pure polite filler return null`() {
        val instant = InstantCommands()
        val empties = listOf(
            "",
            "   ",
            "\t\n\r",
            "...",
            "!!!",
            "Hey SkyTap",
            "Hey SkyTap,",
            "Hey SkyTap, please!",
            "please",
            "can you please",
            "could you please...",
            "open",
            "open   ",
            "open ...",
            "type",
            "type   "
        )
        for (input in empties) {
            assertNull("Expected null for filler/empty input '$input'", instant.match(input))
        }
    }

    // -------------------------------------------------------------------------
    // 2. Scroll modifiers, counts, and repeat window boundaries
    // -------------------------------------------------------------------------

    @Test
    fun `scroll directions modifiers counts and repeat window exact boundary`() {
        var now = 10_000L
        val instant = InstantCommands(clockMs = { now })

        // Repeat before any scroll must not trigger
        assertNull(instant.match("again"))
        assertNull(instant.match("more"))
        assertNull(instant.match("one more"))
        assertNull(instant.match("repeat"))
        assertNull(instant.match("a little more"))
        assertNull(instant.match("a bit more"))
        assertNull(instant.match("slightly more"))

        // Direction & amount modifiers
        assertEquals(listOf(MobileCommand.Scroll(ScrollDirection.UP, 0.55f)), instant.match("scroll up"))
        assertEquals(listOf(MobileCommand.Scroll(ScrollDirection.LEFT, 0.30f)), instant.match("swipe left a little"))
        assertEquals(listOf(MobileCommand.Scroll(ScrollDirection.RIGHT, 0.30f)), instant.match("scroll right a little bit"))
        assertEquals(listOf(MobileCommand.Scroll(ScrollDirection.DOWN, 0.30f)), instant.match("scroll down half a page"))
        assertEquals(listOf(MobileCommand.Scroll(ScrollDirection.DOWN, 0.85f)), instant.match("scroll down a lot"))
        assertEquals(listOf(MobileCommand.Scroll(ScrollDirection.UP, 0.85f)), instant.match("scroll up a screen"))
        assertEquals(
            List(3) { MobileCommand.Scroll(ScrollDirection.DOWN, 0.85f) },
            instant.match("scroll down a page 3 times")
        )
        // Count capped at 5
        assertEquals(
            List(5) { MobileCommand.Scroll(ScrollDirection.DOWN, 0.55f) },
            instant.match("scroll down 9 times")
        )

        // Repeat at exact 15_000ms boundary succeeds and refreshes timer
        now += InstantCommands.REPEAT_WINDOW_MS
        assertEquals(listOf(MobileCommand.Scroll(ScrollDirection.DOWN, 0.55f)), instant.match("again"))

        // "a little more" halves lastScrollAmount (0.55 * 0.5 = 0.275), clamped >= 0.20f
        now += 1_000L
        assertEquals(listOf(MobileCommand.Scroll(ScrollDirection.DOWN, 0.275f)), instant.match("slightly more"))

        // After 15_001ms past last repeat, repeat expires
        now += InstantCommands.REPEAT_WINDOW_MS + 1L
        assertNull(instant.match("again"))
        assertNull(instant.match("a little more"))

        // Halving 0.30f clamps at 0.20f (0.15f -> 0.20f)
        assertEquals(listOf(MobileCommand.Scroll(ScrollDirection.UP, 0.30f)), instant.match("scroll up a bit"))
        now += 500L
        assertEquals(listOf(MobileCommand.Scroll(ScrollDirection.UP, 0.20f)), instant.match("a bit more"))
    }

    // -------------------------------------------------------------------------
    // 3. Nav precedence over open & domain handling
    // -------------------------------------------------------------------------

    @Test
    fun `navigation shortcuts take precedence over open regex`() {
        val instant = InstantCommands()
        assertEquals(listOf(MobileCommand.Nav(MobileNavAction.RECENTS)), instant.match("open recents"))
        assertEquals(listOf(MobileCommand.Nav(MobileNavAction.RECENTS)), instant.match("open app switcher"))
        assertEquals(listOf(MobileCommand.Nav(MobileNavAction.NOTIFICATIONS)), instant.match("open notifications"))
        assertEquals(listOf(MobileCommand.Nav(MobileNavAction.NOTIFICATIONS)), instant.match("open the notification shade"))
        assertEquals(listOf(MobileCommand.Nav(MobileNavAction.QUICK_SETTINGS)), instant.match("open quick settings"))
        assertEquals(listOf(MobileCommand.OpenTarget("Settings")), instant.match("open Settings"))
    }

    @Test
    fun `bare domains get https prefix and overly long open targets return null`() {
        val instant = InstantCommands()
        assertEquals(listOf(MobileCommand.OpenTarget("https://github.com")), instant.match("open github.com"))
        assertEquals(listOf(MobileCommand.OpenTarget("https://example.org/docs")), instant.match("open example.org/docs"))
        assertEquals(listOf(MobileCommand.OpenTarget("https://kotlin.dev")), instant.match("launch kotlin.dev"))
        assertEquals(listOf(MobileCommand.OpenTarget("https://openai.ai")), instant.match("open openai.ai"))
        assertEquals(listOf(MobileCommand.OpenTarget("https://gov.in")), instant.match("open gov.in"))

        // > 60 chars falls through to planner
        val longTarget = "A".repeat(61)
        assertNull(instant.match("open $longTarget"))
        val maxTarget = "A".repeat(60)
        assertEquals(listOf(MobileCommand.OpenTarget(maxTarget)), instant.match("open $maxTarget"))
    }

    // -------------------------------------------------------------------------
    // 4. Multilingual inputs
    // -------------------------------------------------------------------------

    @Test
    fun `multilingual commands fall through to planner while unicode open and type payloads work`() {
        val instant = InstantCommands()

        // Non-English navigation/scroll commands must NOT falsely trigger English instant regexes
        val nonEnglishCommands = listOf(
            "volver atrás",
            "ir a inicio",
            "desplazar hacia abajo",
            "retour",
            "descendre un peu",
            "zurückgehen",
            "nach unten scrollen",
            "नीचे स्क्रॉल करें",
            "वापस जाओ",
            "العودة",
            "مرر لأسفل",
            "下へスクロール",
            "戻る",
            "向下滚动",
            "返回主页",
            "위로 스크롤",
            "назад"
        )
        for (phrase in nonEnglishCommands) {
            assertNull("Non-English phrase should fall through to planner: '$phrase'", instant.match(phrase))
        }

        // English verb with unicode/emoji app names and dictation payloads
        assertEquals(listOf(MobileCommand.OpenTarget("微信")), instant.match("open 微信"))
        assertEquals(listOf(MobileCommand.OpenTarget("Яндекс")), instant.match("launch Яндекс"))
        assertEquals(listOf(MobileCommand.TypeText("नमस्ते")), instant.match("type नमस्ते"))
        assertEquals(listOf(MobileCommand.TypeText("こんにちは 🚀")), instant.match("type \"こんにちは 🚀\""))
        assertEquals(listOf(MobileCommand.TypeText("café ☕")), instant.match("type 'café ☕'"))
    }

    // -------------------------------------------------------------------------
    // 5. Partial matches & conversational/multi-step phrases that MUST NOT trigger
    // -------------------------------------------------------------------------

    @Test
    fun `partial matches and multi-step phrases must NOT trigger instant commands`() {
        val instant = InstantCommands()
        // Prime scroll state so repeat partial matches are also tested
        instant.match("scroll down")

        val mustNotMatch = listOf(
            // Partial / prefix / suffix collisions on nav verbs
            "background",
            "back up my photos",
            "go back two pages",
            "go back to the previous app",
            "homework",
            "home depot",
            "go home and turn off wifi",
            "recent calls",
            "notifications are annoying",
            "turn off notifications",
            "quick settings tile",

            // Partial / multi-step scroll phrases
            "scrollable list",
            "scroll down and click the first result",
            "scroll down until you see Pricing",
            "swipe left to delete this email",
            "scroll up twice",
            "scroll down 10 times",
            "scroll diagonally",

            // Partial / multi-step repeat phrases
            "try again later",
            "again please tell me",
            "more details about this",
            "a little more context",

            // Partial / multi-step open phrases
            "opening hours",
            "launcher settings",
            "open WhatsApp and message Mom",
            "open Gmail then search for invoices",
            "open Maps to find coffee nearby",
            "open Chrome for news",
            "open Settings, Wi-Fi",
            "open Amazon and order batteries",
            "open Uber to book a ride",
            "open Calendar; check tomorrow",

            // Partial / multi-step type phrases
            "typing test",
            "typewriter",
            "type a reply to Anna",
            "type an email to boss",
            "type the password",
            "type my address",
            "type some notes about the meeting",
            "type hello and press send",
            "type hello, world",
            "type hello?",
            "type line1\nline2",
            "type \"hello\" and send it",

            // Conversational questions / unrelated instructions
            "what is on my screen?",
            "tap the blue button",
            "click settings",
            "search for weather in Delhi"
        )

        for (phrase in mustNotMatch) {
            assertNull("Must NOT match instant command: '$phrase'", instant.match(phrase))
        }
    }

    // -------------------------------------------------------------------------
    // 6. Bug-revealing tests (verified against current src/main)
    // -------------------------------------------------------------------------

    @Test
    fun `BUG open with full https URL is wrongly rejected by TASKY_WORDS colon`() {
        val instant = InstantCommands()
        // InstantCommands.kt:89 checks !target.contains("://"), yet line 86 TASKY_WORDS rejects ':'!
        assertEquals(
            listOf(MobileCommand.OpenTarget("https://github.com")),
            instant.match("open https://github.com")
        )
    }

    @Test
    fun `BUG bare domain regex misses subdomains multi-part TLDs and uppercase domains`() {
        val instant = InstantCommands()
        // InstantCommands.kt:142 only allows single-label host, single TLD, lowercase
        assertEquals(
            listOf(MobileCommand.OpenTarget("https://docs.google.com")),
            instant.match("open docs.google.com")
        )
        assertEquals(
            listOf(MobileCommand.OpenTarget("https://bbc.co.uk")),
            instant.match("open bbc.co.uk")
        )
        assertEquals(
            listOf(MobileCommand.OpenTarget("https://GITHUB.COM")),
            instant.match("open GITHUB.COM")
        )
    }

    @Test
    fun `BUG multi-step type with two quoted strings bypasses TASKY_WORDS guard`() {
        val instant = InstantCommands()
        // InstantCommands.kt:102 only checks startsWith('"') && endsWith('"'), so this becomes TypeText("hi\" and press \"Send")!
        assertNull(
            "Multi-step phrase with two quoted strings must fall through to planner",
            instant.match("type \"hi\" and press \"Send\"")
        )
    }

    @Test
    fun `BUG unquoted type silently strips trailing exclamation and period punctuation`() {
        val instant = InstantCommands()
        // InstantCommands.kt:27 runs trimEnd('.', '!') before TYPE_REGEX
        assertEquals(listOf(MobileCommand.TypeText("hello!")), instant.match("type hello!"))
        assertEquals(listOf(MobileCommand.TypeText("v1.0.")), instant.match("type v1.0."))
    }

    @Test
    fun `BUG polite question with trailing question mark fails to match`() {
        val instant = InstantCommands()
        // POLITE_PREFIX strips "Can you "/"Could you " (question form), but '?' is not trimmed at line 27/121
        assertEquals(listOf(MobileCommand.Nav(MobileNavAction.BACK)), instant.match("Can you go back?"))
        assertEquals(listOf(MobileCommand.Scroll(ScrollDirection.DOWN, 0.55f)), instant.match("Could you scroll down please?"))
    }

    @Test
    fun `BUG scroll down 0 times executes 1 scroll and scroll down 2 pages ignores page magnitude`() {
        val instant = InstantCommands()
        // InstantCommands.kt:75 coerces 0 to 1!
        assertNull("scroll down 0 times should not scroll", instant.match("scroll down 0 times"))
        // InstantCommands.kt:69-75 leaves group 2 empty on "scroll down 2 pages", giving 0.55f instead of 0.85f
        assertEquals(
            List(2) { MobileCommand.Scroll(ScrollDirection.DOWN, 0.85f) },
            instant.match("scroll down 2 pages")
        )
    }

    @Test
    fun `BUG open regex falsely triggers on conversational non-app phrases`() {
        val instant = InstantCommands()
        // InstantCommands.kt:83-88 lacks article/conversational guard that TYPE_REGEX has
        assertNull("Conversational 'open my latest email' must go to planner", instant.match("open my latest email"))
        assertNull("Conversational 'open the first link' must go to planner", instant.match("open the first link"))
        assertNull("Ambiguous 'open the app' must go to planner", instant.match("open the app"))
        assertNull("Ambiguous 'open app' must go to planner", instant.match("open app"))
        assertNull("Conversational 'open this link' must go to planner", instant.match("open this link"))
        assertNull("Conversational 'open a new tab' must go to planner", instant.match("open a new tab"))
        assertNull("Conversational 'open the menu' must go to planner", instant.match("open the menu"))
        assertEquals(listOf(MobileCommand.OpenTarget("Google Maps")), instant.match("open Google Maps"))
    }

    @Test
    fun `additional instant edges - urls, comma please, escaped quotes, clock skew, type cap`() {
        var now = 20_000L
        val instant = InstantCommands(clockMs = { now })

        // Comma before please & question mark
        assertEquals(listOf(MobileCommand.Nav(MobileNavAction.BACK)), instant.match("go back, please!"))
        assertEquals(listOf(MobileCommand.Nav(MobileNavAction.HOME)), instant.match("go home, please?"))

        // Full URLs with paths/queries pass; multi-step URLs and dangerous schemes return null
        assertEquals(
            listOf(MobileCommand.OpenTarget("https://github.com/org/repo")),
            instant.match("open https://github.com/org/repo")
        )
        assertEquals(
            listOf(MobileCommand.OpenTarget("http://example.org/docs?v=1")),
            instant.match("open http://example.org/docs?v=1")
        )
        assertNull(instant.match("open https://github.com and search issues"))
        assertNull(instant.match("open javascript:alert(1)"))
        assertNull(instant.match("open tel:911"))

        // Scroll N screens / singular page
        assertEquals(
            List(3) { MobileCommand.Scroll(ScrollDirection.UP, 0.85f) },
            instant.match("scroll up 3 screens")
        )
        assertEquals(
            listOf(MobileCommand.Scroll(ScrollDirection.DOWN, 0.85f)),
            instant.match("scroll down 1 page")
        )

        // Clock moving backwards must not falsely satisfy repeat window
        now -= 5_000L
        assertNull(instant.match("again"))

        // Single quoted literal with escaped inner quotes works; unbalanced escaped end quote falls through
        assertEquals(
            listOf(MobileCommand.TypeText("hello \"quoted\" world")),
            instant.match("type \"hello \\\"quoted\\\" world\"")
        )
        assertNull(instant.match("type \"hi\\\" and send"))

        // Oversized type payload is capped at StreamingLineParser.MAX_TYPE_CHARS
        val huge = "x".repeat(5_000)
        val typed = instant.match("type \"$huge\"")
        assertEquals(1, typed?.size)
        assertEquals(
            com.skytap.core.commands.StreamingLineParser.MAX_TYPE_CHARS,
            (typed?.first() as MobileCommand.TypeText).text.length
        )
    }
}
