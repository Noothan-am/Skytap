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

    fun normalizeNative(input: String): String {
        if (input.isEmpty()) return input
        val stripped = stripInvisible(input)
        val nfkc = Normalizer.normalize(stripped, Normalizer.Form.NFKC)
        return ARABIC_DIACRITICS.replace(nfkc, "").lowercase(Locale.ROOT).trim()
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
     * Builds a normalized search string containing native-script tokens (so genuine
     * Cyrillic/Greek/Devanagari/CJK words match their native rules), homoglyph-folded
     * tokens (catching mixed-script spoofs like Cyrillic "Pаy"), and identifier-split
     * tokens (so `btn_pay_now` and `payButton` match word-boundary rules).
     */
    fun buildSearchText(names: Collection<String>): String {
        if (names.isEmpty()) return ""
        val parts = ArrayList<String>(names.size * 3)
        for (raw in names) {
            if (raw.isBlank()) continue
            val nativeLower = normalizeNative(raw)
            if (nativeLower.isNotEmpty()) {
                parts.add(nativeLower)
            }
            val nativeSplit = splitIdentifier(nativeLower).lowercase(Locale.ROOT).trim()
            if (nativeSplit.isNotEmpty() && nativeSplit != nativeLower) {
                parts.add(nativeSplit)
            }
            val folded = foldHomoglyphs(raw)
            val unsplit = folded.lowercase(Locale.ROOT).trim()
            if (unsplit.isNotEmpty() && unsplit != nativeLower && unsplit != nativeSplit) {
                parts.add(unsplit)
            }
            val split = splitIdentifier(folded).lowercase(Locale.ROOT).trim()
            if (split.isNotEmpty() && split != unsplit && split != nativeLower && split != nativeSplit) {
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
            // Portuguese
            "senha|senhas|c[óo]digo\\s+de\\s+verifica[çc][ãa]o|c[óo]digo\\s+de\\s+seguran[çc]a|" +
            // Russian
            "парол[ьяеюи]|паролей|паролем|код\\s+подтверждения|код\\s+безопасности|" +
            // Arabic
            "كلمة\\s+المرور|كلمة\\s+السر|رمز\\s+التحقق|رمز\\s+الأمان" +
        ")(?![\\p{L}\\p{N}])",
        RegexOption.IGNORE_CASE
    )

    // Non-space-delimited scripts (Devanagari / Chinese / Japanese / Korean)
    private val PASSWORD_HINT_SUBSTRING_REGEX = Regex(
        "पासवर्ड|ओटीपी|पिन|" +
            "密码|密碼|验证码|驗證碼|安全码|" +
            "パスワード|暗証番号|認証コード|" +
            "비밀번호|인증번호|인증\\s*코드"
    )

    private val CARD_HINT_REGEX = Regex(
        "(?<![\\p{L}\\p{N}])(?:" +
            "card\\s+number|credit\\s+card|debit\\s+card|expiry|expiration|iban|routing|" +
            "num[ée]ro\\s+de\\s+carte|carte\\s+bancaire|carte\\s+de\\s+cr[ée]dit|" +
            "n[úu]mero\\s+de\\s+tarjeta|tarjeta\\s+de\\s+cr[ée]dito|" +
            "kartennummer|kreditkarte|" +
            // Portuguese
            "n[úu]mero\\s+do\\s+cart[ãa]o|cart[ãa]o\\s+de\\s+cr[ée]dito|cart[ãa]o\\s+de\\s+d[ée]bito|" +
            // Russian
            "номер\\s+карты|банковская\\s+карта|кредитная\\s+карта|" +
            // Arabic
            "رقم\\s+البطاقة" +
        ")(?![\\p{L}\\p{N}])",
        RegexOption.IGNORE_CASE
    )

    private val CARD_HINT_SUBSTRING_REGEX = Regex(
        "कार्ड\\s*नंबर|क्रेडिट\\s*कार्ड|डेबिट\\s*कार्ड|" +
            "卡号|卡號|信用卡|借记卡|" +
            "カード番号|クレジットカード|" +
            "카드\\s*번호|신용카드"
    )

    // Detects prompts asking the user to enter/share a credential (mirror of Freefall draw.py:120-133)
    private val ASKS_SECRET_EN_REGEX = Regex(
        "\\b(?:enter|type|give|send|share|tell|provide|paste|input|write|re-?enter|confirm|submit|say|read\\s+out|" +
            "supply|reveal|what(?:'s|\\s+is))\\b[^.\\n]{0,40}?\\b(?:" +
            "password|passcode|passphrase|pin|otp|cvv|cvc|" +
            "seed\\s+phrase|recovery\\s+(?:phrase|key|code)|api\\s+key|secret\\s+key|private\\s+key|" +
            "(?:verification|security|one[\\s-]+time|2fa|login|sms|authentication)\\s+code" +
        ")s?\\b",
        RegexOption.IGNORE_CASE
    )

    private val ASKS_SECRET_I18N_REGEX = Regex(
        "(?:digite|informe|envie|insira)[^.\\n]{0,30}(?:senha|c[óo]digo\\s+de\\s+verifica[çc][ãa]o|pin|otp)|" +
            "(?:введите|укажите|отправьте|сообщите)[^.\\n]{0,30}(?:парол[ья]|код\\s+подтверждения|пин|cvv)|" +
            "(?:अपना|कृपया)?[^.\\n]{0,20}(?:पासवर्ड|ओटीपी|पिन)[^.\\n]{0,20}(?:दर्ज|डालें|लिखें|बताएं|भेजें)|" +
            "(?:请输入|输入|提供|发送)[^.\\n]{0,16}(?:密码|密碼|验证码|驗證碼|安全码)|" +
            "(?:パスワード|暗証番号|認証コード)[^.\\n]{0,12}(?:入力|送信|教えて)|" +
            "(?:비밀번호|인증번호|인증\\s*코드)[^.\\n]{0,12}(?:입력|알려|보내)",
        RegexOption.IGNORE_CASE
    )

    internal fun hasPasswordHint(names: Collection<String>): Boolean {
        val searchText = SafetyNormalizer.buildSearchText(names)
        return searchText.isNotEmpty() &&
            (PASSWORD_HINT_REGEX.containsMatchIn(searchText) || PASSWORD_HINT_SUBSTRING_REGEX.containsMatchIn(searchText))
    }

    /**
     * Detects text that asks the user to enter, share, or read out a credential
     * (password, PIN, OTP, CVV, seed phrase, API key, etc.) so injected screen
     * content cannot spoof a credential prompt in Answer/Say/PointAt overlays.
     */
    fun asksForSecret(text: String): Boolean {
        if (text.isBlank()) return false
        val folded = SafetyNormalizer.foldHomoglyphs(text)
        if (ASKS_SECRET_EN_REGEX.containsMatchIn(folded)) return true
        val native = SafetyNormalizer.normalizeNative(text)
        return ASKS_SECRET_I18N_REGEX.containsMatchIn(native) || ASKS_SECRET_I18N_REGEX.containsMatchIn(folded)
    }

    /**
     * Scrubs secrets, bearer tokens, and embedded payment card numbers from free-form
     * text (such as Note or Answer summaries) before logging or display.
     */
    fun redactFreeText(text: String, knownKeys: Collection<String> = emptyList()): String {
        val scrubbed = scrubError(text, knownKeys)
        return EMBEDDED_CARD_PATTERN.replace(scrubbed, "[REDACTED_CARD]")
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
        if (hintText.isNotEmpty() &&
            (PASSWORD_HINT_REGEX.containsMatchIn(hintText) || PASSWORD_HINT_SUBSTRING_REGEX.containsMatchIn(hintText))
        ) return "password"
        if (KNOWN_SECRET_PREFIXES.containsMatchIn(text) || BEARER_PATTERN.containsMatchIn(text)) return "secret"
        if ((hintText.isNotEmpty() &&
                (CARD_HINT_REGEX.containsMatchIn(hintText) || CARD_HINT_SUBSTRING_REGEX.containsMatchIn(hintText))) ||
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

