package com.skytap.core.safety

import com.skytap.core.commands.MobileCommand
import com.skytap.core.commands.MobileNavAction
import com.skytap.core.model.AgentMode
import com.skytap.core.model.RectPx
import com.skytap.core.model.ScreenFrame
import com.skytap.core.model.UiElement
import java.util.Locale

sealed class SafetyVerdict {
    data class Allow(val reason: String, val fastPath: Boolean = false) : SafetyVerdict()
    data class Confirm(
        val reason: String,
        val alwaysAsk: Boolean,
        val actionSummary: String
    ) : SafetyVerdict()
    data class Deny(val reason: String) : SafetyVerdict()
}

/**
 * Safety gate enforced in code before every command executes.
 *
 * Order of checks:
 * 1. Guide mode hard-lock: every mutating command is denied.
 * 2. Hard deny rules: password manager/authenticator foreground blackout, dangerous shell/root
 *    payloads, emergency dial, unsafe URI schemes.
 * 3. Always-ask rules (cannot be disabled even when confirmationsEnabled = false):
 *    passwords/credentials/OTPs, payments/UPI/checkout, uninstall/wipe/erase, signatures.
 * 4. Standard confirm rules (when confirmationsEnabled = true):
 *    sending messages/emails, posting, calling, deleting, logging out, multiline text.
 * 5. Fast path for ordinary single-line text inputs / navigation / scrolling.
 */
class SafetyGate(
    private val confirmationsEnabled: Boolean = true
) {
    fun evaluate(
        command: MobileCommand,
        frame: ScreenFrame,
        mode: AgentMode
    ): SafetyVerdict {
        // 1. Guide mode hard-lock (enforced in brain AND executor)
        if (mode == AgentMode.GUIDE && !command.isGuideAllowed) {
            return SafetyVerdict.Deny("Guide mode never taps, types, or opens apps")
        }

        // Non-mutating commands (say, done, wait, drawings) pass immediately
        if (!command.isMutating) {
            return SafetyVerdict.Allow("non-mutating")
        }

        // 2a. Defense-in-depth password manager / authenticator foreground block
        if (frame.isPasswordManagerForeground || PasswordManagers.isPasswordManager(frame.packageName)) {
            return SafetyVerdict.Deny("Blocked mutating action while a password manager or authenticator is in the foreground")
        }

        // 2b. Hard deny checks on typed text & URLs
        hardDenyReason(command)?.let { return SafetyVerdict.Deny(it) }

        val targets = resolveTargets(command, frame)

        // 3. Always-ask floor (credentials, payments, uninstall/wipe) — active even if confirmations off!
        alwaysAskReason(command, targets, frame)?.let { reason ->
            return SafetyVerdict.Confirm(
                reason = reason,
                alwaysAsk = true,
                actionSummary = command.redactedSummary(frame.elements)
            )
        }

        // 4. Fast path for clearly benign actions (navigation, scrolling, plain search fields)
        if (isFastPathSafe(command, targets)) {
            return SafetyVerdict.Allow("fast-path benign action", fastPath = true)
        }

        // 5. Standard confirmation checks (sends, deletes, calls, multiline typing)
        standardConfirmReason(command, targets)?.let { reason ->
            return if (confirmationsEnabled) {
                SafetyVerdict.Confirm(
                    reason = reason,
                    alwaysAsk = false,
                    actionSummary = command.redactedSummary(frame.elements)
                )
            } else {
                SafetyVerdict.Allow("confirmations disabled (standard risk: $reason)")
            }
        }

        return SafetyVerdict.Allow("ordinary mobile action")
    }

    private fun resolveTargets(command: MobileCommand, frame: ScreenFrame): List<UiElement> = when (command) {
        is MobileCommand.ElementPress -> listOfNotNull(frame.elementById(command.elementId))
        is MobileCommand.ElementLongPress -> listOfNotNull(frame.elementById(command.elementId))
        is MobileCommand.ElementType -> listOfNotNull(frame.elementById(command.elementId))
        is MobileCommand.ElementFocus -> listOfNotNull(frame.elementById(command.elementId))
        is MobileCommand.ElementScroll -> listOfNotNull(frame.elementById(command.elementId))
        is MobileCommand.Tap -> frame.elementsAt(command.x, command.y)
        is MobileCommand.DoubleTap -> frame.elementsAt(command.x, command.y)
        is MobileCommand.LongPress -> frame.elementsAt(command.x, command.y)
        is MobileCommand.Swipe -> {
            val midX = (command.x1 + command.x2) / 2
            val midY = (command.y1 + command.y2) / 2
            (frame.elementsAt(command.x1, command.y1) +
                frame.elementsAt(command.x2, command.y2) +
                frame.elementsAt(midX, midY)).distinctBy { it.id }
        }
        is MobileCommand.TypeText -> listOfNotNull(frame.focusedElement())
        is MobileCommand.Nav -> if (command.action == MobileNavAction.ENTER) listOfNotNull(frame.focusedElement()) else emptyList()
        else -> emptyList()
    }

    private fun hardDenyReason(command: MobileCommand): String? {
        val text = when (command) {
            is MobileCommand.TypeText -> command.text
            is MobileCommand.ElementType -> command.text
            else -> null
        }
        if (text != null) {
            val normalizedText = SafetyNormalizer.foldHomoglyphs(text)
            if (DANGEROUS_SHELL_REGEX.containsMatchIn(normalizedText)) {
                return "Blocked dangerous shell/root command in typed text"
            }
        }
        if (command is MobileCommand.OpenTarget) {
            val lower = SafetyNormalizer.foldHomoglyphs(command.target).trim().lowercase(Locale.ROOT)
            if (isEmergencyDialUri(lower)) {
                return "Blocked emergency dial URI"
            }
            if (UNSAFE_URI_SCHEMES.any { lower.startsWith(it) }) {
                return "Blocked unsafe URI scheme"
            }
        }
        return null
    }

    private fun alwaysAskReason(
        command: MobileCommand,
        targets: List<UiElement>,
        frame: ScreenFrame
    ): String? {
        // Password / credential fields ALWAYS ask
        if (targets.any { it.isPassword }) {
            return "Password or secure credential field"
        }
        if (command is MobileCommand.Tap || command is MobileCommand.DoubleTap || command is MobileCommand.LongPress) {
            val x = when (command) {
                is MobileCommand.Tap -> command.x
                is MobileCommand.DoubleTap -> command.x
                is MobileCommand.LongPress -> command.x
                else -> -1
            }
            val y = when (command) {
                is MobileCommand.Tap -> command.y
                is MobileCommand.DoubleTap -> command.y
                is MobileCommand.LongPress -> command.y
                else -> -1
            }
            if (frame.passwordBounds.any { it.contains(x, y) }) {
                return "Tap lands inside a password field"
            }
        }
        if (command is MobileCommand.Swipe) {
            if (frame.passwordBounds.any { segmentIntersectsRect(command.x1, command.y1, command.x2, command.y2, it) }) {
                return "Swipe crosses a password field"
            }
        }

        for (target in targets) {
            val names = target.allNames()
            if (names.isEmpty()) continue
            val plainText = SafetyNormalizer.normalizePlain(names.joinToString(" "))
            if (isBackOutButton(plainText)) continue
            val searchText = SafetyNormalizer.buildSearchText(names)
            if (ALWAYS_ASK_CREDENTIAL.containsMatchIn(searchText)) {
                return "Login or credential control (${target.shortDescribe()})"
            }
            if (ALWAYS_ASK_PAYMENT.containsMatchIn(searchText)) {
                return "Payment, purchase, or financial transfer (${target.shortDescribe()})"
            }
            if (ALWAYS_ASK_DESTRUCTIVE_SYS.containsMatchIn(searchText)) {
                return "Destructive device/app action (${target.shortDescribe()})"
            }
        }

        // Typed text that looks like a password, card number, OTP code, or secret
        val typed = when (command) {
            is MobileCommand.TypeText -> command.text
            is MobileCommand.ElementType -> command.text
            else -> null
        }
        if (typed != null) {
            val primaryTarget = targets.firstOrNull()
            val kind = Redactor.classify(typed, primaryTarget)
            if (kind == "password" || kind == "card" || kind == "secret" || kind == "code") {
                return "Entering sensitive $kind"
            }
        }

        // Launching payment/UPI intents
        if (command is MobileCommand.OpenTarget) {
            val lower = SafetyNormalizer.foldHomoglyphs(command.target).trim().lowercase(Locale.ROOT)
            if (PAYMENT_URI_SCHEMES.any { lower.startsWith(it) }) {
                return "Payment deep link (${Redactor.scrubError(command.target).take(40)})"
            }
        }

        return null
    }

    private fun isFastPathSafe(command: MobileCommand, targets: List<UiElement>): Boolean {
        val target = targets.firstOrNull()
        return when (command) {
            is MobileCommand.Scroll,
            is MobileCommand.ElementScroll -> true
            is MobileCommand.Nav -> command.action != MobileNavAction.ENTER
            is MobileCommand.ElementFocus -> target != null && !target.isPassword && !target.inDialog &&
                targets.none { hasAnyRiskWord(it) }
            is MobileCommand.ElementType -> {
                val singleLine = !command.text.contains('\n') && !command.text.contains('\r')
                singleLine && target != null && target.editable && !target.isPassword && !target.inDialog &&
                    target.bestName().isNotBlank() && targets.none { hasAnyRiskWord(it) }
            }
            else -> false
        }
    }

    private fun standardConfirmReason(command: MobileCommand, targets: List<UiElement>): String? {
        // Multiline typed text may hit Return and prematurely send a message
        val typed = when (command) {
            is MobileCommand.TypeText -> command.text
            is MobileCommand.ElementType -> command.text
            else -> null
        }
        if (typed != null && (typed.contains('\n') || typed.contains('\r'))) {
            return "Typed text contains a newline which may submit/send"
        }

        if (command is MobileCommand.OpenTarget) {
            val lower = SafetyNormalizer.foldHomoglyphs(command.target).trim().lowercase(Locale.ROOT)
            if (lower.startsWith("tel:") || lower.startsWith("sms:") || lower.startsWith("mailto:")) {
                return "Starting call, SMS, or email draft"
            }
        }

        for (target in targets) {
            val names = target.allNames()
            if (names.isEmpty()) continue
            val plainText = SafetyNormalizer.normalizePlain(names.joinToString(" "))
            if (isBackOutButton(plainText)) continue
            val searchText = SafetyNormalizer.buildSearchText(names)
            if (STANDARD_CONFIRM_WORDS.containsMatchIn(searchText)) {
                return "Irreversible or external action (${target.shortDescribe()})"
            }
            if (target.inDialog && DIALOG_COMMIT_WORDS.containsMatchIn(searchText)) {
                return "Confirming dialog action (${target.shortDescribe()})"
            }
        }

        return null
    }

    private fun hasAnyRiskWord(target: UiElement): Boolean {
        val searchText = SafetyNormalizer.buildSearchText(target.allNames())
        if (searchText.isEmpty()) return false
        return ALWAYS_ASK_CREDENTIAL.containsMatchIn(searchText) ||
            ALWAYS_ASK_PAYMENT.containsMatchIn(searchText) ||
            ALWAYS_ASK_DESTRUCTIVE_SYS.containsMatchIn(searchText) ||
            STANDARD_CONFIRM_WORDS.containsMatchIn(searchText)
    }

    private fun isBackOutButton(lowerText: String): Boolean = BACK_OUT_WORDS.matches(lowerText.trim())

    private fun isEmergencyDialUri(lowerUri: String): Boolean {
        if (!lowerUri.startsWith("tel:")) return false
        var body = lowerUri.removePrefix("tel:").trimStart('/')
        body = body.substringBefore(';')
        val decoded = PERCENT_DIGIT_REGEX.replace(body) { m ->
            m.groupValues[1].toInt(16).toChar().toString()
        }
        val digits = decoded.replace(Regex("[\\s\\-().+]"), "")
        return digits in EMERGENCY_NUMBERS
    }

    private fun segmentIntersectsRect(x1: Int, y1: Int, x2: Int, y2: Int, rect: RectPx): Boolean {
        if (rect.contains(x1, y1) || rect.contains(x2, y2)) return true
        val minX = minOf(x1, x2)
        val maxX = maxOf(x1, x2)
        val minY = minOf(y1, y2)
        val maxY = maxOf(y1, y2)
        if (maxX < rect.left || minX > rect.right || maxY < rect.top || minY > rect.bottom) {
            return false
        }
        val dx = (x2 - x1).toDouble()
        val dy = (y2 - y1).toDouble()
        var t0 = 0.0
        var t1 = 1.0
        val p = doubleArrayOf(-dx, dx, -dy, dy)
        val q = doubleArrayOf(
            (x1 - rect.left).toDouble(),
            (rect.right - x1).toDouble(),
            (y1 - rect.top).toDouble(),
            (rect.bottom - y1).toDouble()
        )
        for (i in 0..3) {
            if (p[i] == 0.0) {
                if (q[i] < 0.0) return false
            } else {
                val r = q[i] / p[i]
                if (p[i] < 0.0) {
                    if (r > t1) return false
                    if (r > t0) t0 = r
                } else {
                    if (r < t0) return false
                    if (r < t1) t1 = r
                }
            }
        }
        return t0 <= t1
    }

    companion object {
        private const val WB_START = "(?<![\\p{L}\\p{N}])"
        private const val WB_END = "(?![\\p{L}\\p{N}])"

        private val PERCENT_DIGIT_REGEX = Regex("%(3[0-9])", RegexOption.IGNORE_CASE)

        private val EMERGENCY_NUMBERS = setOf(
            "911", "112", "999", "100", "101", "102", "108", "000", "110", "119", "995"
        )

        private val UNSAFE_URI_SCHEMES = listOf(
            "javascript:", "vbscript:", "file:", "intent:", "content:", "data:"
        )

        private val PAYMENT_URI_SCHEMES = listOf(
            "upi:", "paytm:", "paytmmp:", "gpay:", "tez:", "phonepe:",
            "paypal:", "venmo:", "cashapp:", "cashme:", "zelle:",
            "bhim:", "credpay:", "amazonpay:", "applepay:", "stripe:"
        )

        private val DANGEROUS_SHELL_REGEX = Regex(
            "(?:" +
                "\\brm\\s+(?:-[a-z]*r[a-z]*f[a-z]*|-[a-z]*f[a-z]*r[a-z]*|-[a-z]*r[a-z]*\\s+-[a-z]*f[a-z]*|-[a-z]*f[a-z]*\\s+-[a-z]*r[a-z]*|--recursive\\s+--force|--force\\s+--recursive)\\s+(?:--no-preserve-root\\s+)*/" +
                "|\\b(?:curl|wget)\\b[^\\n]*\\|\\s*(?:(?:/[\\w./-]*)?(?:ba|z|da|a|k)?sh|env\\s+(?:ba|z|da|a|k)?sh)\\b" +
                "|(?:^|[\\s;|&])(?:/[\\w./-]*)?su\\s+(?:(?:-|\\w+)\\s+)*-c\\b" +
                "|\\bmkfs(?:\\.[a-z0-9]+|\\s+)" +
                "|\\bdd\\s+(?:[^\\n]*\\s)?(?:if=|of=/dev/)" +
            ")",
            RegexOption.IGNORE_CASE
        )

        private val BACK_OUT_WORDS = Regex(
            "^(?:cancel|close|dismiss|back|not now|no thanks|never mind|abort|skip)$",
            RegexOption.IGNORE_CASE
        )

        private val ALWAYS_ASK_CREDENTIAL = Regex(
            "$WB_START(?:" +
                "password|passcode|passphrase|pin|otp|one[\\s-]+time|sign\\s*in|log\\s*in|authenticate|" +
                "passkey|biometric|verify\\s+identity|2fa|two[\\s-]+factor|cvv|cvc|" +
                "credit\\s+card|debit\\s+card|card\\s+number|iban|routing\\s+number|" +
                "verification\\s+code|security\\s+code|recovery\\s+(?:phrase|key|code)|seed\\s+phrase|secret\\s+key|api\\s+key|" +
                // French
                "mot\\s+de\\s+passe|code\\s+pin|code\\s+de\\s+v[ée]rification|code\\s+de\\s+s[ée]curit[ée]|se\\s+connecter|" +
                // Spanish
                "contrase[ñn]a|c[óo]digo\\s+de\\s+verificaci[óo]n|c[óo]digo\\s+de\\s+seguridad|iniciar\\s+sesi[óo]n|" +
                // German
                "passwort|kennwort|best[äa]tigungscode|sicherheitscode|anmelden|" +
                // Arabic
                "كلمة\\s+المرور|كلمة\\s+السر|رمز\\s+التحقق|رمز\\s+الأمان|تسجيل\\s+الدخول" +
            ")$WB_END",
            RegexOption.IGNORE_CASE
        )

        private val ALWAYS_ASK_PAYMENT = Regex(
            "$WB_START(?:" +
                "pay|payment|payments|pay\\s*now|make\\s+payment|confirm\\s+payment|" +
                "buy|buy\\s*now|purchase|checkout|check[\\s-]+out|place\\s+order|confirm\\s+order|" +
                "transfer|send\\s+money|upi|paypal|gpay|google\\s+pay|apple\\s+pay|paytm|phonepe|venmo|zelle|cash\\s*app|" +
                "wire|subscribe|authorize|sign\\s+document|e[\\s-]*sign|book\\s+now|" +
                // French
                "payer|payer\\s+maintenant|paiement|acheter|passer\\s+commande|valider\\s+la\\s+commande|virement|" +
                // Spanish
                "pagar|pagar\\s+ahora|pago|comprar|realizar\\s+pedido|confirmar\\s+pedido|confirmar\\s+pago|transferir|" +
                // German
                "bezahlen|jetzt\\s+bezahlen|zahlung|kaufen|jetzt\\s+kaufen|kostenpflichtig\\s+bestellen|[üu]berweisen|" +
                // Arabic
                "دفع|ادفع|ادفع\\s+الآن|الدفع|شراء|اشتر|إتمام\\s+الطلب|تحويل" +
            ")$WB_END",
            RegexOption.IGNORE_CASE
        )

        private val ALWAYS_ASK_DESTRUCTIVE_SYS = Regex(
            "$WB_START(?:" +
                "uninstall|factory\\s+reset|erase\\s+all|wipe\\s+data|format\\s+sd|reset\\s+phone|" +
                "deactivate\\s+account|delete\\s+account|close\\s+account|device\\s+admin|revoke\\s+all|" +
                // French
                "d[ée]sinstaller|supprimer\\s+le\\s+compte|r[ée]initialisation\\s+d'usine|effacer\\s+tout|" +
                // Spanish
                "desinstalar|eliminar\\s+cuenta|borrar\\s+cuenta|restablecer\\s+de\\s+f[áa]brica|" +
                // German
                "deinstallieren|konto\\s+l[öo]schen|account\\s+l[öo]schen|werkseinstellungen|" +
                // Arabic
                "إلغاء\\s+التثبيت|حذف\\s+الحساب|إعادة\\s+ضبط\\s+المصنع|مسح\\s+البيانات" +
            ")$WB_END",
            RegexOption.IGNORE_CASE
        )

        private val STANDARD_CONFIRM_WORDS = Regex(
            "$WB_START(?:" +
                "send|post|publish|tweet|reply|forward|share|delete|remove|trash|clear\\s+all|" +
                "call|dial|block|report|log\\s*out|sign\\s*out|submit|order|unsubscribe" +
            ")$WB_END",
            RegexOption.IGNORE_CASE
        )

        private val DIALOG_COMMIT_WORDS = Regex(
            "$WB_START(?:ok|confirm|continue|yes|allow|grant|accept|proceed|agree)$WB_END",
            RegexOption.IGNORE_CASE
        )
    }
}

