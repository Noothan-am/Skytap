package com.skytap.core.safety

import com.skytap.core.model.UiElement
import java.text.Normalizer
import java.util.Locale

/**
 * Shared text normalization utilities for SafetyGate, Redactor, and UiElement so
 * invisible characters, fullwidth forms, Cyrillic/Greek homoglyphs, and snake_case /
 * camelCase identifiers cannot bypass safety or redaction checks.
 */
internal object SafetyNormalizer {
    private val INVISIBLE_CHARS = Regex("[\\p{Cf}\\u034F\\u180E]")
    private val ARABIC_DIACRITICS = Regex("[\\u064B-\\u065F\\u0670]")
    private val CAMEL_SPLIT_1 = Regex("([a-z0-9])([A-Z])")
    private val CAMEL_SPLIT_2 = Regex("([A-Z]+)([A-Z][a-z])")
    private val IDENTIFIER_SEPARATORS = Regex("[_/.:]+")

    private val CONFUSABLES: Map<Char, Char> = mapOf(
        // Cyrillic uppercase -> Latin uppercase
        '\u0410' to 'A', // А
        '\u0412' to 'B', // В
        '\u0421' to 'C', // С
        '\u0415' to 'E', // Е
        '\u0401' to 'E', // Ё
        '\u041D' to 'H', // Н
        '\u0406' to 'I', // І
        '\u0407' to 'I', // Ї
        '\u0408' to 'J', // Ј
        '\u041A' to 'K', // К
        '\u041C' to 'M', // М
        '\u041E' to 'O', // О
        '\u0420' to 'P', // Р
        '\u0405' to 'S', // Ѕ
        '\u0422' to 'T', // Т
        '\u0425' to 'X', // Х
        '\u04AE' to 'Y', // Ү
        // Cyrillic lowercase -> Latin lowercase
        '\u0430' to 'a', // а
        '\u0441' to 'c', // с
        '\u0501' to 'd', // ԁ
        '\u0435' to 'e', // е
        '\u0451' to 'e', // ё
        '\u0454' to 'e', // є
        '\u04BB' to 'h', // һ
        '\u0456' to 'i', // і
        '\u0457' to 'i', // ї
        '\u0458' to 'j', // ј
        '\u043A' to 'k', // к
        '\u043E' to 'o', // о
        '\u0440' to 'p', // р
        '\u0455' to 's', // ѕ
        '\u0443' to 'y', // у
        '\u0445' to 'x', // х
        '\u0475' to 'v', // ѵ
        '\u051D' to 'w', // ԝ
        // Greek uppercase -> Latin uppercase
        '\u0391' to 'A', // Α
        '\u0392' to 'B', // Β
        '\u0395' to 'E', // Ε
        '\u0396' to 'Z', // Ζ
        '\u0397' to 'H', // Η
        '\u0399' to 'I', // Ι
        '\u039A' to 'K', // Κ
        '\u039C' to 'M', // Μ
        '\u039D' to 'N', // Ν
        '\u039F' to 'O', // Ο
        '\u03A1' to 'P', // Ρ
        '\u03A4' to 'T', // Τ
        '\u03A5' to 'Y', // Υ
        '\u03A7' to 'X', // Χ
        // Greek lowercase -> Latin lowercase
        '\u03B1' to 'a', // α
        '\u03B5' to 'e', // ε
        '\u03B9' to 'i', // ι
        '\u03BA' to 'k', // κ
        '\u03BF' to 'o', // ο
        '\u03C1' to 'p', // ρ
        '\u03C4' to 't', // τ
        '\u03C5' to 'u', // υ
        '\u03BD' to 'v', // ν
        '\u03C7' to 'x'  // χ
    )

    fun stripInvisible(input: String): String {
        if (input.isEmpty()) return input
        return INVISIBLE_CHARS.replace(input, "")
    }

    fun foldHomoglyphs(input: String): String {
        if (input.isEmpty()) return input
        val stripped = stripInvisible(input)
        val nfkc = Normalizer.normalize(stripped, Normalizer.Form.NFKC)
        val sb = StringBuilder(nfkc.length)
        for (ch in nfkc) {
            sb.append(CONFUSABLES[ch] ?: ch)
        }
        return ARABIC_DIACRITICS.replace(sb.toString(), "")
    }

    fun normalizePlain(input: String): String =
        foldHomoglyphs(input).lowercase(Locale.ROOT).trim()

    fun splitIdentifier(input: String): String {
        var s = IDENTIFIER_SEPARATORS.replace(input, " ")
        s = CAMEL_SPLIT_1.replace(s, "$1 $2")
        s = CAMEL_SPLIT_2.replace(s, "$1 $2")
        return s
    }

    /**
     * Builds a normalized search string containing both the folded original tokens
     * (preserving mixed-case words like "PaY") and identifier-split tokens (so
     * `btn_pay_now` and `payButton` match word-boundary rules).
     */
    fun buildSearchText(names: Collection<String>): String {
        if (names.isEmpty()) return ""
        val parts = ArrayList<String>(names.size * 2)
        for (raw in names) {
            if (raw.isBlank()) continue
            val folded = foldHomoglyphs(raw)
            val unsplit = folded.lowercase(Locale.ROOT).trim()
            if (unsplit.isNotEmpty()) {
                parts.add(unsplit)
            }
            val split = splitIdentifier(folded).lowercase(Locale.ROOT).trim()
            if (split.isNotEmpty() && split != unsplit) {
                parts.add(split)
            }
        }
        return parts.joinToString(" ")
    }
}

/**
 * Keeps sensitive typed text and API keys out of logs, run histories, and error banners.
 */
object Redactor {
    private val OTP_PATTERN = Regex("^\\d{4,8}$")
    private val EMBEDDED_CARD_PATTERN = Regex("(?<![A-Za-z0-9_])(?:\\d[ \\t-]*){12,18}\\d(?![A-Za-z0-9_])")

    private val BEARER_PATTERN = Regex(
        "(?<![A-Za-z0-9_])Bearer\\s+[A-Za-z0-9._\\-+/=]{8,}",
        RegexOption.IGNORE_CASE
    )

    private val KNOWN_SECRET_PREFIXES = Regex(
        "(?:" +
            "(?<![A-Za-z0-9_])sk-[A-Za-z0-9_\\-*•]{6,}" +
            "|AIza[0-9A-Za-z_\\-*•]{6,}" +
            "|(?<![A-Za-z0-9_])(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9_*•]{8,}" +
            "|(?<![A-Za-z0-9_])github_pat_[A-Za-z0-9_*•]{12,}" +
            "|(?<![A-Za-z0-9_])(?:AKIA|ASIA)[0-9A-Z*•]{12,}" +
            "|(?<![A-Za-z0-9_])gsk_[A-Za-z0-9_\\-*•]{8,}" +
            "|(?<![A-Za-z0-9_])hf_[A-Za-z0-9_\\-*•]{8,}" +
            "|(?<![A-Za-z0-9_])xox[baprs]-[A-Za-z0-9_\\-*•]{10,}" +
        ")"
    )

    private val JSON_SECRET_FIELD = Regex(
        """("(?:api[_-]?key|x-api-key|x-goog-api-key|access[_-]?token|auth[_-]?token|secret[_-]?key|client[_-]?secret|authorization)"\s*:\s*")([^"\r\n]{4,})(")""",
        RegexOption.IGNORE_CASE
    )

    private val URL_SECRET_PARAM = Regex(
        """([?&](?:api[_-]?key|apikey|key|token|access[_-]?token|auth|secret)=)([^&\s#"']{6,})""",
        RegexOption.IGNORE_CASE
    )

    private val PASSWORD_HINT_REGEX = Regex(
        "(?<![\\p{L}\\p{N}])(?:" +
            "password|passcode|pin|otp|one[\\s-]+time|two[\\s-]+factor|2fa|" +
            "verification\\s+code|security\\s+code|cvv|cvc|secret|passphrase|recovery|" +
            "mot\\s+de\\s+passe|code\\s+pin|code\\s+de\\s+v[ée]rification|code\\s+de\\s+s[ée]curit[ée]|" +
            "contrase[ñn]a|clave|c[óo]digo\\s+de\\s+verificaci[óo]n|c[óo]digo\\s+de\\s+seguridad|" +
            "passwort|kennwort|best[äa]tigungscode|sicherheitscode|" +
            "كلمة\\s+المرور|كلمة\\s+السر|رمز\\s+التحقق|رمز\\s+الأمان" +
        ")(?![\\p{L}\\p{N}])",
        RegexOption.IGNORE_CASE
    )

    private val CARD_HINT_REGEX = Regex(
        "(?<![\\p{L}\\p{N}])(?:" +
            "card\\s+number|credit\\s+card|debit\\s+card|expiry|expiration|iban|routing|" +
            "num[ée]ro\\s+de\\s+carte|carte\\s+bancaire|carte\\s+de\\s+cr[ée]dit|" +
            "n[úu]mero\\s+de\\s+tarjeta|tarjeta\\s+de\\s+cr[ée]dito|" +
            "kartennummer|kreditkarte|رقم\\s+البطاقة" +
        ")(?![\\p{L}\\p{N}])",
        RegexOption.IGNORE_CASE
    )

    internal fun hasPasswordHint(names: Collection<String>): Boolean {
        val searchText = SafetyNormalizer.buildSearchText(names)
        return searchText.isNotEmpty() && PASSWORD_HINT_REGEX.containsMatchIn(searchText)
    }

    /**
     * Never returns the typed characters themselves — only length and inferred kind.
     */
    fun redactTypedText(text: String, target: UiElement?): String {
        val len = text.length
        val kind = classify(text, target)
        return "[typed $len chars: $kind]"
    }

    fun classify(text: String, target: UiElement?): String {
        if (target?.isPassword == true) return "password"
        val hintText = if (target != null) SafetyNormalizer.buildSearchText(target.allNames()) else ""
        if (hintText.isNotEmpty() && PASSWORD_HINT_REGEX.containsMatchIn(hintText)) return "password"
        if (KNOWN_SECRET_PREFIXES.containsMatchIn(text) || BEARER_PATTERN.containsMatchIn(text)) return "secret"
        if ((hintText.isNotEmpty() && CARD_HINT_REGEX.containsMatchIn(hintText)) ||
            EMBEDDED_CARD_PATTERN.containsMatchIn(text)
        ) return "card"
        if (OTP_PATTERN.matches(text.trim())) return "code"
        return "text"
    }

    /**
     * Scrub API keys and bearer tokens before surfacing or logging any provider error.
     */
    fun scrubError(message: String, knownKeys: Collection<String> = emptyList()): String {
        var out = message
        for (rawKey in knownKeys) {
            val variants = linkedSetOf(
                rawKey,
                rawKey.trim(),
                SafetyNormalizer.stripInvisible(rawKey).trim()
            ).filter { it.length >= 6 }
            for (key in variants) {
                out = out.replace(key, "[REDACTED_KEY]")
                // Also scrub truncated key prefixes at the end of a clipped error body
                if (key.length >= 8 && out.length >= 8) {
                    val maxPrefix = minOf(key.length - 1, out.length)
                    for (len in maxPrefix downTo 8) {
                        if (out.endsWith(key.substring(0, len))) {
                            out = out.substring(0, out.length - len) + "[REDACTED_KEY]"
                            break
                        }
                    }
                }
            }
        }
        out = BEARER_PATTERN.replace(out, "[REDACTED_KEY]")
        out = KNOWN_SECRET_PREFIXES.replace(out, "[REDACTED_KEY]")
        out = JSON_SECRET_FIELD.replace(out) { m -> "${m.groupValues[1]}[REDACTED_KEY]${m.groupValues[3]}" }
        out = URL_SECRET_PARAM.replace(out) { m -> "${m.groupValues[1]}[REDACTED_KEY]" }
        return out
    }
}

/**
 * Android password manager and 2FA authenticator packages whose windows must be blacked out / blocked.
 */
object PasswordManagers {
    private val PACKAGES = setOf(
        "com.agilebits.onepassword",
        "com.onepassword.android",
        "com.1password.android",
        "com.x8bit.bitwarden",
        "com.bitwarden.authenticator",
        "com.kunzisoft.keepass.free",
        "com.kunzisoft.keepass.libre",
        "com.kunzisoft.keepass.pro",
        "keepass2android.keepass2android",
        "keepass2android.keepass2android_nonet",
        "com.lastpass.lpandroid",
        "com.lastpass.authenticator",
        "com.dashlane",
        "com.dashlane.authenticator",
        "proton.android.pass",
        "com.nordpass.android.app.vault",
        "com.samsung.android.samsungpass",
        "com.samsung.android.samsungpassautofill",
        "com.google.android.gms.credential",
        "com.android.credentialmanager",
        "com.callpod.android_apps.keeper",
        "com.enpass.app",
        "io.enpass.app",
        "com.roboform.android",
        "com.zoho.vault",
        "com.safeincloud",
        "com.safeincloud.free",
        "com.google.android.apps.authenticator2",
        "com.azure.authenticator",
        "com.authy.authy",
        "com.twilio.authy",
        "com.beemdevelopment.aegis",
        "com.yubico.yubioath",
        "com.duosecurity.duomobile",
        "com.twofasapp",
        "org.fedorahosted.freeotp",
        "org.liberty.android.freeotpplus",
        "com.okta.android.auth",
        "com.salesforce.authenticator",
        "io.ente.auth"
    )

    fun isPasswordManager(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val lower = packageName.trim().lowercase(Locale.ROOT)
        return lower in PACKAGES ||
            lower.contains("onepassword") ||
            lower.contains("1password") ||
            lower.contains("bitwarden") ||
            lower.contains("keepass") ||
            lower.contains("lastpass") ||
            lower.contains("dashlane") ||
            lower.contains("enpass") ||
            lower.contains("nordpass") ||
            lower.contains("roboform") ||
            lower.contains("safeincloud") ||
            lower.contains("proton.android.pass") ||
            lower.contains("samsungpass") ||
            lower.contains("credentialmanager")
    }
}

