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

        // Non-mutating commands (say, answer, done, wait, drawings, notes):
        // block spoofed credential prompts in overlay/reply text (defense against screen prompt injection).
        if (!command.isMutating) {
            overlayDisplayText(command)?.let { text ->
                if (Redactor.asksForSecret(text)) {
                    return SafetyVerdict.Deny("Blocked spoofed credential prompt in overlay/reply text")
                }
            }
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

        // 5. Standard confirmation checks (sends, chat Enter, deletes, calls, bookings, multiline typing)
        standardConfirmReason(command, targets, frame)?.let { reason ->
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

    private fun overlayDisplayText(command: MobileCommand): String? = when (command) {
        is MobileCommand.Answer -> command.text
        is MobileCommand.Say -> command.text
        is MobileCommand.PointAt -> command.label
        is MobileCommand.ElementPoint -> command.label
        is MobileCommand.Circle -> command.label
        is MobileCommand.ElementCircle -> command.label
        is MobileCommand.Highlight -> command.label
        is MobileCommand.ElementHighlight -> command.label
        is MobileCommand.ElementBox -> command.label
        is MobileCommand.StepBadge -> command.label
        is MobileCommand.ElementStepBadge -> command.label
        else -> null
    }?.takeIf { it.isNotBlank() }

    private fun resolveTargets(command: MobileCommand, frame: ScreenFrame): List<UiElement> = when (command) {
        is MobileCommand.ElementPress -> listOfNotNull(frame.elementById(command.elementId))
        is MobileCommand.ElementDoubleTap -> listOfNotNull(frame.elementById(command.elementId))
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
        if (command is MobileCommand.ElementPress || command is MobileCommand.ElementDoubleTap || command is MobileCommand.ElementLongPress) {
            if (targets.any { el -> frame.passwordBounds.any { it.contains(el.bounds.centerX, el.bounds.centerY) } }) {
                return "Action lands inside a password field"
            }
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
            if (matchesCredential(searchText)) {
                return "Login or credential control (${target.shortDescribe()})"
            }
            if (matchesPayment(searchText)) {
                return "Payment, purchase, or financial transfer (${target.shortDescribe()})"
            }
            if (matchesDestructiveSys(searchText)) {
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

    private fun standardConfirmReason(
        command: MobileCommand,
        targets: List<UiElement>,
        frame: ScreenFrame
    ): String? {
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

        // Pressing Enter inside WhatsApp/messaging/mail apps (when NOT in a search bar) can send a message
        if (command is MobileCommand.Nav && command.action == MobileNavAction.ENTER) {
            val focused = targets.firstOrNull()
            val focusedText = focused?.let { SafetyNormalizer.buildSearchText(it.allNames()) }.orEmpty()
            val isSearch = focusedText.isNotEmpty() && SEARCH_FIELD_REGEX.containsMatchIn(focusedText)
            if (!isSearch) {
                val appInfo = "${frame.packageName} ${frame.appLabel}"
                val inChatOrMail = CHAT_OR_MAIL_APP_REGEX.containsMatchIn(appInfo)
                val inMessageField = focusedText.isNotEmpty() && MESSAGE_INPUT_REGEX.containsMatchIn(focusedText)
                if (inChatOrMail || inMessageField) {
                    val label = frame.appLabel.ifBlank { frame.packageName.ifBlank { "chat" } }
                    return "Final step: pressing Enter to send or submit in $label"
                }
            }
        }

        for (target in targets) {
            val names = target.allNames()
            if (names.isEmpty()) continue
            val plainText = SafetyNormalizer.normalizePlain(names.joinToString(" "))
            if (isBackOutButton(plainText)) continue
            val searchText = SafetyNormalizer.buildSearchText(names)
            if (matchesStandardConfirm(searchText)) {
                return "Irreversible or external action (${target.shortDescribe()})"
            }
            if (target.inDialog && DIALOG_COMMIT_WORDS.containsMatchIn(searchText)) {
                return "Confirming dialog action (${target.shortDescribe()})"
            }
        }

        return null
    }

    private fun matchesCredential(searchText: String): Boolean =
        ALWAYS_ASK_CREDENTIAL.containsMatchIn(searchText) ||
            ALWAYS_ASK_CREDENTIAL_SUBSTRING.containsMatchIn(searchText)

    private fun matchesPayment(searchText: String): Boolean =
        ALWAYS_ASK_PAYMENT.containsMatchIn(searchText) ||
            ALWAYS_ASK_PAYMENT_SUBSTRING.containsMatchIn(searchText)

    private fun matchesDestructiveSys(searchText: String): Boolean =
        ALWAYS_ASK_DESTRUCTIVE_SYS.containsMatchIn(searchText) ||
            ALWAYS_ASK_DESTRUCTIVE_SYS_SUBSTRING.containsMatchIn(searchText)

    private fun matchesStandardConfirm(searchText: String): Boolean =
        STANDARD_CONFIRM_WORDS.containsMatchIn(searchText) ||
            STANDARD_CONFIRM_SUBSTRING.containsMatchIn(searchText)

    private fun hasAnyRiskWord(target: UiElement): Boolean {
        val searchText = SafetyNormalizer.buildSearchText(target.allNames())
        if (searchText.isEmpty()) return false
        return matchesCredential(searchText) ||
            matchesPayment(searchText) ||
            matchesDestructiveSys(searchText) ||
            matchesStandardConfirm(searchText)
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
                // Portuguese
                "senha|senhas|c[óo]digo\\s+de\\s+verifica[çc][ãa]o|c[óo]digo\\s+de\\s+seguran[çc]a|iniciar\\s+sess[ãa]o|" +
                // Russian
                "парол[ьяеюи]|паролей|паролем|код\\s+подтверждения|код\\s+безопасности|войти|" +
                // Arabic
                "كلمة\\s+المرور|كلمة\\s+السر|رمز\\s+التحقق|رمز\\s+الأمان|تسجيل\\s+الدخول" +
            ")$WB_END",
            RegexOption.IGNORE_CASE
        )

        // Non-space-delimited scripts (Hindi Devanagari, Chinese, Japanese, Korean)
        private val ALWAYS_ASK_CREDENTIAL_SUBSTRING = Regex(
            "पासवर्ड|ओटीपी|पिन|लॉग\\s*इन|साइन\\s*इन|" +
                "密码|密碼|验证码|驗證碼|安全码|登录|登入|" +
                "パスワード|暗証番号|認証コード|ログイン|サインイン|" +
                "비밀번호|인증번호|인증\\s*코드|로그인"
        )

        private val ALWAYS_ASK_PAYMENT = Regex(
            "$WB_START(?:" +
                "pay|payment|payments|pay\\s*now|make\\s+payment|confirm\\s+payment|" +
                "buy|buy\\s*now|purchase|checkout|check[\\s-]+out|place\\s+order|confirm\\s+order|" +
                "transfer|send\\s+money|upi|paypal|gpay|google\\s+pay|apple\\s+pay|paytm|phonepe|venmo|zelle|cash\\s*app|" +
                "wire|subscribe|authorize|sign\\s+document|e[\\s-]*sign|book\\s+now|" +
                // Hinglish (Romanized Hindi)
                "pay\\s+(?:karo|kardo|karein|karen|kijiye|karna|kar\\s+(?:do|dena|dijiye|dein))|" +
                "khar(?:i|ee)d(?:o|iye|ein|en|na)|khar(?:i|ee)d\\s+(?:lo|lijiye|len|lein|do|dijiye|dein)|" +
                "bhugtaa?n(?:\\s+(?:karo|kardo|karein|karen|kijiye|karna|kar\\s+(?:do|dena|dijiye|dein)))?|" +
                "(?<!alphabetical )(?<!ascending )(?<!descending )(?<!reverse )(?<!numerical )(?<!chronological )(?<!sahi )(?<!ulta )order\\s+(?:place\\s+)?(?:karo|kardo|karein|karen|kijiye|karna|kar\\s+(?:do|dena|dijiye|dein))|" +
                // French
                "payer|payer\\s+maintenant|paiement|acheter|passer\\s+commande|valider\\s+la\\s+commande|virement|" +
                // Spanish & Portuguese
                "pagar|pagar\\s+ahora|pagar\\s+agora|pago|pagamento|comprar|finalizar\\s+compra|" +
                "realizar\\s+pedido|confirmar\\s+pedido|confirmar\\s+pago|confirmar\\s+pagamento|transferir|" +
                // German
                "bezahlen|jetzt\\s+bezahlen|zahlung|kaufen|jetzt\\s+kaufen|kostenpflichtig\\s+bestellen|[üu]berweisen|" +
                // Russian
                "оплатить|оплати|оплата|купить|купи|покупка|перевести|оформить\\s+заказ|" +
                // Arabic
                "دفع|ادفع|ادفع\\s+الآن|الدفع|شراء|اشتر|إتمام\\s+الطلب|تحويل" +
            ")$WB_END",
            RegexOption.IGNORE_CASE
        )

        private val ALWAYS_ASK_PAYMENT_SUBSTRING = Regex(
            "भुगतान|खरीद|पेमेंट|ऑर्डर\\s*करें|ऑर्डर\\s*करो|" +
                "支付|付款|购买|購買|结账|結帳|下单|下單|转账|轉帳|" +
                "支払|購入|決済|送金|注文する|注文を確定|注文確定|" +
                "결제|구매|구입|송금|주문하|주문\\s*확정"
        )

        private val ALWAYS_ASK_DESTRUCTIVE_SYS = Regex(
            "$WB_START(?:" +
                "uninstall|factory\\s+reset|erase\\s+all|wipe\\s+data|format\\s+sd|reset\\s+phone|" +
                "deactivate\\s+account|delete\\s+account|close\\s+account|device\\s+admin|revoke\\s+all|" +
                // French
                "d[ée]sinstaller|supprimer\\s+le\\s+compte|r[ée]initialisation\\s+d'usine|effacer\\s+tout|" +
                // Spanish & Portuguese
                "desinstalar|eliminar\\s+cuenta|borrar\\s+cuenta|excluir\\s+conta|apagar\\s+conta|" +
                "restablecer\\s+de\\s+f[áa]brica|redefinir\\s+para\\s+f[áa]brica|" +
                // German
                "deinstallieren|konto\\s+l[öo]schen|account\\s+l[öo]schen|werkseinstellungen|" +
                // Russian
                "деинсталлировать|удалить\\s+приложение|удалить\\s+аккаунт|сброс\\s+настроек|" +
                // Arabic
                "إلغاء\\s+التثبيت|حذف\\s+الحساب|إعادة\\s+ضبط\\s+المصنع|مسح\\s+البيانات" +
            ")$WB_END",
            RegexOption.IGNORE_CASE
        )

        private val ALWAYS_ASK_DESTRUCTIVE_SYS_SUBSTRING = Regex(
            "अनइंस्टॉल|फ़ैक्टरी\\s*रीसेट|फैक्टरी\\s*रीसेट|अकाउंट\\s*हटा|" +
                "卸载|卸載|恢复出厂|恢復出廠|注销账号|註銷帳號|" +
                "アンインストール|初期化|アカウント削除|" +
                "앱\\s*삭제|공장\\s*초기화|계정\\s*삭제|회원\\s*탈퇴"
        )

        private val STANDARD_CONFIRM_WORDS = Regex(
            "$WB_START(?:" +
                "send|send\\s+message|post|publish|tweet|reply|forward|share|delete|remove|trash|clear\\s+all|" +
                "call|dial|video\\s+call|voice\\s+call|start\\s+call|place\\s+call|" +
                "book|reserve|block|report|log\\s*out|sign\\s*out|submit|" +
                "(?<!alphabetical )(?<!ascending )(?<!descending )(?<!reverse )(?<!numerical )(?<!chronological )(?<!sahi )(?<!ulta )order|" +
                "unsubscribe|" +
                // Hinglish (Romanized Hindi)
                "bhej(?:o|iye|ein|en|na|do|de)|bhej\\s+(?:do|de|dena|dijiye|dein|den)|" +
                "(?<!popup )(?<!pop-up )(?<!filter )(?<!filters )(?<!ad )(?<!ads )(?<!banner )(?<!notification )(?<!overlay )(?<!selection )(?:hatao|hataiye|hatayein|hatana|hataa?\\s+(?:do|de|dena|dijiye|dein|den))|" +
                "mitao|mitaiye|mitayein|mitana|mitaa?\\s+(?:do|de|dena|dijiye|dein|den)|" +
                "delete\\s+(?:karo|kardo|karein|karen|kijiye|karna|kar\\s+(?:do|dena|dijiye|dein))|" +
                // Portuguese
                "enviar|envie|apagar|apague|excluir|exclua|remover|" +
                // Russian
                "удалить|удали|удаление|отправить|отправь|отправка" +
            ")$WB_END",
            RegexOption.IGNORE_CASE
        )

        private val STANDARD_CONFIRM_SUBSTRING = Regex(
            "हटा|भेज|मिटा|डिलीट|" +
                "发送|發送|删除|刪除|移除|" +
                "送信|削除|消去|" +
                "삭제|보내|전송|지우기|제거"
        )

        private val DIALOG_COMMIT_WORDS = Regex(
            "$WB_START(?:ok|confirm|continue|yes|allow|grant|accept|proceed|agree)$WB_END",
            RegexOption.IGNORE_CASE
        )

        private val SEARCH_FIELD_REGEX = Regex(
            "$WB_START(?:search|find|query|url|address|omnibox)$WB_END",
            RegexOption.IGNORE_CASE
        )

        private val CHAT_OR_MAIL_APP_REGEX = Regex(
            "(?:whatsapp|telegram|signal|messenger|messages|mms|sms|slack|discord|teams|gmail|mail|outlook|chat|instagram|twitter)",
            RegexOption.IGNORE_CASE
        )

        private val MESSAGE_INPUT_REGEX = Regex(
            "$WB_START(?:message|type\\s+a\\s+message|reply|compose|comment|chat|post|caption|email)$WB_END",
            RegexOption.IGNORE_CASE
        )
    }
}

