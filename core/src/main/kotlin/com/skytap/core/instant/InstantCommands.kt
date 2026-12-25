package com.skytap.core.instant

import com.skytap.core.commands.MobileCommand
import com.skytap.core.commands.MobileNavAction
import com.skytap.core.commands.ScrollDirection

/**
 * Instant mobile commands matched in <1 ms with zero model call and zero API key.
 *
 * All returned commands still go through the exact same SafetyGate and AgentMode.
 * Any multi-step or conversational phrase returns null and routes to the AI planner.
 */
class InstantCommands(
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private var lastScrollDirection: ScrollDirection? = null
    private var lastScrollAmount: Float = 0.55f
    private var lastScrollAtMs: Long = 0L

    fun match(rawInput: String): List<MobileCommand>? {
        var raw = rawInput.trim()
        if (raw.isEmpty()) return null

        // Strip polite prefixes and trailing "please"
        raw = POLITE_PREFIX.replace(raw, "").trim()
        raw = PLEASE_SUFFIX.replace(raw, "").trim()
        if (raw.isEmpty()) return null

        val text = raw.trimEnd('.', '!', '?').trim()
        if (text.isNotEmpty()) {
            val lower = text.lowercase()

            // 1. Repeat last scroll ("again", "keep scrolling", "another page", "a little more") within 15 seconds
            if (REPEAT_AGAIN.matches(lower)) {
                val dir = lastScrollDirection ?: return null
                val now = clockMs()
                val elapsed = now - lastScrollAtMs
                if (elapsed in 0L..REPEAT_WINDOW_MS) {
                    lastScrollAtMs = now
                    return listOf(MobileCommand.Scroll(dir, lastScrollAmount))
                }
                return null
            }
            if (REPEAT_ANOTHER_PAGE.matches(lower)) {
                val dir = lastScrollDirection ?: return null
                val now = clockMs()
                val elapsed = now - lastScrollAtMs
                if (elapsed in 0L..REPEAT_WINDOW_MS) {
                    lastScrollAmount = 0.85f
                    lastScrollAtMs = now
                    return listOf(MobileCommand.Scroll(dir, 0.85f))
                }
                return null
            }
            if (REPEAT_LITTLE_MORE.matches(lower)) {
                val dir = lastScrollDirection ?: return null
                val now = clockMs()
                val elapsed = now - lastScrollAtMs
                if (elapsed in 0L..REPEAT_WINDOW_MS) {
                    val half = (lastScrollAmount * 0.5f).coerceAtLeast(0.2f)
                    lastScrollAtMs = now
                    return listOf(MobileCommand.Scroll(dir, half))
                }
                return null
            }

            // 2. Navigation shortcuts
            when {
                NAV_BACK.matches(lower) -> return listOf(MobileCommand.Nav(MobileNavAction.BACK))
                NAV_HOME.matches(lower) -> return listOf(MobileCommand.Nav(MobileNavAction.HOME))
                NAV_RECENTS.matches(lower) -> return listOf(MobileCommand.Nav(MobileNavAction.RECENTS))
                NAV_NOTIFICATIONS.matches(lower) -> return listOf(MobileCommand.Nav(MobileNavAction.NOTIFICATIONS))
                NAV_QUICK_SETTINGS.matches(lower) -> return listOf(MobileCommand.Nav(MobileNavAction.QUICK_SETTINGS))
                NAV_ENTER.matches(lower) -> return listOf(MobileCommand.Nav(MobileNavAction.ENTER))
            }

            // 3. Page scroll ("page down" / "page up") & Scroll / swipe commands
            PAGE_SCROLL_REGEX.matchEntire(lower)?.let { m ->
                val dir = if (m.groupValues[1] == "up") ScrollDirection.UP else ScrollDirection.DOWN
                lastScrollDirection = dir
                lastScrollAmount = 0.85f
                lastScrollAtMs = clockMs()
                return listOf(MobileCommand.Scroll(dir, 0.85f))
            }

            SCROLL_REGEX.matchEntire(lower)?.let { m ->
                val dir = when (m.groupValues[1]) {
                    "up" -> ScrollDirection.UP
                    "down" -> ScrollDirection.DOWN
                    "left" -> ScrollDirection.LEFT
                    "right" -> ScrollDirection.RIGHT
                    else -> return null
                }
                val modifier = m.groupValues[2].trim()
                val unit = m.groupValues[4].trim()
                val amount = when {
                    modifier.contains("bit") || modifier.contains("little") || modifier.contains("half") -> 0.30f
                    modifier.contains("lot") || modifier.contains("page") || modifier.contains("screen") -> 0.85f
                    unit.startsWith("page") || unit.startsWith("screen") -> 0.85f
                    else -> 0.55f
                }
                val count = m.groupValues[3].toIntOrNull()?.coerceIn(1, 5) ?: 1
                lastScrollDirection = dir
                lastScrollAmount = amount
                lastScrollAtMs = clockMs()
                return List(count) { MobileCommand.Scroll(dir, amount) }
            }

            // 4. Open app, full HTTP(S) URL, or bare domain ("open WhatsApp", "open github.com")
            OPEN_REGEX.matchEntire(text)?.let { m ->
                val target = m.groupValues[1].trim().trimEnd('.')
                if (target.isEmpty() || target.length > 60) {
                    return null
                }
                if (FULL_URL.matches(target)) {
                    return listOf(MobileCommand.OpenTarget(target))
                }
                if (!looksLikeAndroidPackageId(target) && BARE_DOMAIN.matches(target)) {
                    return listOf(MobileCommand.OpenTarget("https://$target"))
                }
                // Multi-step or conversational phrases ("open WhatsApp and message Mom",
                // "open my latest email", "open the first link", "open the app") must go to the planner.
                if (TASKY_WORDS.containsMatchIn(target) ||
                    OPEN_CONVERSATIONAL_START.containsMatchIn(target) ||
                    target.lowercase() in GENERIC_OPEN_TARGETS
                ) {
                    return null
                }
                return listOf(MobileCommand.OpenTarget(target))
            }
        }

        // 5. Direct dictation: `type "hello world"` or short `type hello` (preserves trailing . and !)
        TYPE_REGEX.matchEntire(raw)?.let { m ->
            val payload = m.groupValues[1].trim()
            if (payload.isEmpty()) return null
            // Single balanced quoted literal is explicit; unquoted/multi-part text with tasky phrasing goes to planner
            val isQuoted = isSingleQuotedLiteral(payload)
            if (!isQuoted && (ARTICLE_START.containsMatchIn(payload) || TYPE_TASKY_WORDS.containsMatchIn(payload))) {
                return null
            }
            val cleaned = com.skytap.core.commands.StreamingLineParser.unquote(payload)
                .take(com.skytap.core.commands.StreamingLineParser.MAX_TYPE_CHARS)
            return listOf(MobileCommand.TypeText(cleaned))
        }

        return null
    }

    private fun looksLikeAndroidPackageId(target: String): Boolean {
        if (target.contains('/')) return false
        val lower = target.lowercase()
        val segments = lower.split('.')
        if (segments.size < 3) return false
        val first = segments.first()
        if (first !in PACKAGE_ID_PREFIXES) return false
        if (first in STRICT_REVERSE_DNS_PREFIXES) return true
        val last = segments.last()
        return last == "app" || last !in WEB_SUBDOMAIN_SAFE_TLDS
    }

    private fun isSingleQuotedLiteral(s: String): Boolean {
        if (s.length < 2) return false
        val quote = s.first()
        if ((quote != '"' && quote != '\'') || s.last() != quote) return false
        var i = 1
        while (i < s.length - 1) {
            val c = s[i]
            if (c == '\\') {
                i += 2
                continue
            }
            if (c == quote) return false
            i++
        }
        return i == s.length - 1
    }

    companion object {
        const val REPEAT_WINDOW_MS = 15_000L

        private val POLITE_PREFIX = Regex(
            "^(?:(?:hey|ok|okay)\\s+(?:skytap|freefall)[,\\s]+|(?:skytap|freefall)[,\\s]+|please\\s+|can\\s+you\\s+|could\\s+you\\s+)+",
            RegexOption.IGNORE_CASE
        )
        private val PLEASE_SUFFIX = Regex("(?:,\\s*|\\s+)please[.!?]*$", RegexOption.IGNORE_CASE)
        private val REPEAT_AGAIN = Regex("^(?:again|one\\s+more|repeat|more|keep\\s+scrolling|keep\\s+going|once\\s+more)$")
        private val REPEAT_ANOTHER_PAGE = Regex("^(?:another\\s+page|one\\s+more\\s+page)$")
        private val REPEAT_LITTLE_MORE = Regex("^(?:a\\s+little\\s+more|a\\s+bit\\s+more|slightly\\s+more)$")

        private val NAV_BACK = Regex("^(?:go\\s+)?back$")
        private val NAV_HOME = Regex("^(?:go\\s+)?(?:to\\s+)?home(?:\\s+screen)?$")
        private val NAV_RECENTS = Regex("^(?:show\\s+|open\\s+)?(?:recent\\s+apps?|recents|app\\s+switcher)$")
        private val NAV_NOTIFICATIONS = Regex("^(?:open\\s+|show\\s+|pull\\s+down\\s+)?(?:the\\s+)?notifications?(?:\\s+shade)?$")
        private val NAV_QUICK_SETTINGS = Regex("^(?:open\\s+|show\\s+)?(?:the\\s+)?quick\\s+settings$")
        private val NAV_ENTER = Regex("^(?:press|hit)\\s+(?:enter|return)$")

        private val PAGE_SCROLL_REGEX = Regex("^page\\s+(up|down)$")

        private val SCROLL_REGEX = Regex(
            "^(?:scroll|swipe)\\s+(up|down|left|right)(?:\\s+(a\\s+(?:little\\s+)?bit|a\\s+little|a\\s+lot|half\\s+a\\s+page|a\\s+page|a\\s+screen))?(?:\\s+([1-9])\\s*(times?|pages?|screens?)?)?$"
        )

        private val OPEN_REGEX = Regex("^(?:open|launch)\\s+(?:the\\s+)?(.+?)(?:\\s+app)?$", RegexOption.IGNORE_CASE)
        private val TYPE_REGEX = Regex("^type\\s+(.+)$", RegexOption.IGNORE_CASE)
        private val TASKY_WORDS = Regex(
            "\\b(?:and|then|to|for|with|from|about|message|reply|search|find|check|send|buy|order|book)\\b|[,;:!?]",
            RegexOption.IGNORE_CASE
        )
        private val TYPE_TASKY_WORDS = Regex(
            "\\b(?:and|then|to|for|with|from|about|message|reply|search|find|check|send|buy|order|book)\\b|[,;:?]",
            RegexOption.IGNORE_CASE
        )
        private val ARTICLE_START = Regex("^(?:a|an|the|my|some)\\b", RegexOption.IGNORE_CASE)
        private val OPEN_CONVERSATIONAL_START = Regex(
            "^(?:a|an|the|my|your|his|her|our|their|this|that|these|those|some|any|all|first|second|third|fourth|fifth|last|latest|next|previous|prev|top|bottom|recent|newest|oldest|other|another|current)\\b",
            RegexOption.IGNORE_CASE
        )
        private val GENERIC_OPEN_TARGETS = setOf(
            "app", "it", "link", "url", "page", "tab", "file", "email", "message",
            "photo", "image", "video", "menu", "button", "dialog", "window", "screen",
            "folder", "document", "item", "result", "post", "chat", "thread"
        )
        private val PACKAGE_ID_PREFIXES = setOf("com", "org", "net", "io", "me", "in", "uk")
        private val STRICT_REVERSE_DNS_PREFIXES = setOf("com", "org", "net", "io")
        private val WEB_SUBDOMAIN_SAFE_TLDS = setOf("com", "org", "net", "co", "gov", "edu")
        private val FULL_URL = Regex(
            "^https?://[a-zA-Z0-9](?:[a-zA-Z0-9.-]*[a-zA-Z0-9])?(?::\\d{1,5})?(?:[/?#]\\S*)?$",
            RegexOption.IGNORE_CASE
        )
        private val BARE_DOMAIN = Regex(
            "^(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?\\.)+(?:com|org|net|io|ai|dev|app|in|co|uk|gov|edu|me|xyz|co\\.in|tv|gg|fr|de|jp|ca|au|shop|so|to)(?:/\\S*)?$",
            RegexOption.IGNORE_CASE
        )
    }
}
