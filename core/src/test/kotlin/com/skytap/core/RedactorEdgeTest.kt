package com.skytap.core

import com.skytap.core.agent.ActionExecutor
import com.skytap.core.agent.AgentLoop
import com.skytap.core.agent.ConfirmationHandler
import com.skytap.core.agent.ExecutionResult
import com.skytap.core.agent.RunLogSink
import com.skytap.core.agent.ScreenObserver
import com.skytap.core.commands.MobileCommand
import com.skytap.core.model.AgentMode
import com.skytap.core.model.RectPx
import com.skytap.core.model.RunStepLog
import com.skytap.core.model.ScreenFrame
import com.skytap.core.model.SkyTapConfig
import com.skytap.core.model.UiElement
import com.skytap.core.providers.ApiKeyLookup
import com.skytap.core.providers.GeminiStreamProvider
import com.skytap.core.providers.PlannerRequest
import com.skytap.core.providers.ProviderException
import com.skytap.core.providers.ProviderFactory
import com.skytap.core.safety.PasswordManagers
import com.skytap.core.safety.Redactor
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Edge-case and adversarial tests for Redactor, PasswordManagers, and command/error redaction.
 */
class RedactorEdgeTest {

    private fun field(
        id: Int = 1,
        text: String = "",
        hint: String = "",
        desc: String = "",
        viewId: String = "",
        isPassword: Boolean = false,
        focused: Boolean = false
    ): UiElement = UiElement(
        id = id,
        role = "textfield",
        text = text,
        contentDescription = desc,
        hint = hint,
        viewId = viewId,
        bounds = RectPx(0, 0, 500, 100),
        editable = true,
        isPassword = isPassword,
        focused = focused
    )

    // -------------------------------------------------------------------------
    // 1. Baseline invariants (passing)
    // -------------------------------------------------------------------------

    @Test
    fun `redactTypedText never echoes typed characters across diverse payloads`() {
        val payloads = listOf(
            "" to field(hint = "Search"),
            "hunter2" to field(isPassword = true),
            "SuperSecret!@#\$%^&*()" to field(hint = "Password"),
            "4111-1111-1111-1111" to field(hint = "Search"),
            "482910" to field(hint = "OTP"),
            "sk-proj-1234567890abcdef" to field(hint = "Notes"),
            "line1\nline2\r\nline3" to field(hint = "Message"),
            "пароль🔐كلمة" to field(hint = "Search"),
            "A".repeat(2048) to null
        )

        for ((text, el) in payloads) {
            val out = Redactor.redactTypedText(text, el)
            assertTrue("Must match redaction format: $out", out.startsWith("[typed ${text.length} chars: ") && out.endsWith("]"))
            if (text.isNotEmpty()) {
                assertFalse("Redacted output must NEVER contain typed text: $out", out.contains(text))
            }
        }
    }

    @Test
    fun `MobileCommand redactedSummary never leaks typed text for TypeText and ElementType`() {
        val elements = listOf(
            field(id = 1, hint = "Search"),
            field(id = 2, hint = "Password", isPassword = true)
        )
        val secret = "TopSecretValue_98765"

        val typeTextSummary = MobileCommand.TypeText(secret).redactedSummary(elements)
        assertFalse(typeTextSummary.contains(secret))
        assertTrue(typeTextSummary.contains("[typed ${secret.length} chars:"))

        val elTypeSummary = MobileCommand.ElementType(2, secret).redactedSummary(elements)
        assertFalse(elTypeSummary.contains(secret))
        assertTrue(elTypeSummary.contains("[typed ${secret.length} chars: password]"))

        val searchTypeSummary = MobileCommand.ElementType(1, "running shoes").redactedSummary(elements)
        assertFalse(searchTypeSummary.contains("running shoes"))
        assertTrue(searchTypeSummary.contains("[typed 13 chars: text]"))
    }

    @Test
    fun `scrubError redacts sk-, sk-proj-, sk-ant-, sk-or-v1-, AIza, Bearer, JSON-embedded keys, and knownKeys`() {
        val keys = listOf(
            "sk-1234567890abcdef",
            "sk-proj-abc123def456ghi789",
            "sk-ant-api03-abcdef1234567890-XYZ",
            "sk-or-v1-0123456789abcdef0123456789abcdef",
            "AIzaSyA123456789012345678901234567890",
            "Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjMifQ.sig1234567890"
        )
        for (secret in keys) {
            val raw = """HTTP 401 {"error":{"message":"Invalid credential: $secret"}}"""
            val scrubbed = Redactor.scrubError(raw)
            val tokenPart = secret.removePrefix("Bearer ")
            assertFalse("Key leaked in scrubbed output [$scrubbed] for [$secret]", scrubbed.contains(tokenPart))
            assertTrue("Expected [REDACTED_KEY] placeholder in [$scrubbed]", scrubbed.contains("[REDACTED_KEY]"))
        }

        // Known custom key without standard prefix
        val customKey = "my_custom_vendor_token_998877"
        val customJson = """{"headers":{"x-api-key":"$customKey"},"error":"denied"}"""
        val scrubbedCustom = Redactor.scrubError(customJson, knownKeys = listOf(customKey))
        assertFalse(scrubbedCustom.contains(customKey))
        assertTrue(scrubbedCustom.contains("[REDACTED_KEY]"))
    }

    @Test
    fun `classify handles password flag, English hints, cards, OTPs, secrets, and plain text`() {
        assertEquals("password", Redactor.classify("abc", field(isPassword = true)))
        assertEquals("password", Redactor.classify("abc", field(hint = "Enter Password")))
        assertEquals("password", Redactor.classify("abc", field(viewId = "com.app:id/et_password")))
        assertEquals("password", Redactor.classify("123", field(hint = "CVV")))
        assertEquals("card", Redactor.classify("4111 1111 1111 1111", field(hint = "Search")))
        assertEquals("card", Redactor.classify("4111-1111-1111-1111", null))
        assertEquals("card", Redactor.classify("12/29", field(hint = "Expiry")))
        assertEquals("code", Redactor.classify("482910", field(hint = "Search")))
        assertEquals("secret", Redactor.classify("sk-ant-api03-abcdef1234567890", field(hint = "Notes")))
        assertEquals("text", Redactor.classify("hello world", field(hint = "Search")))
    }

    @Test
    fun `PasswordManagers recognizes listed packages with case and whitespace and rejects benign or blank`() {
        val known = listOf(
            "com.agilebits.onepassword",
            "com.onepassword.android",
            "com.x8bit.bitwarden",
            "COM.X8BIT.BITWARDEN",
            "  com.x8bit.bitwarden  ",
            "com.bitwarden.authenticator",
            "com.kunzisoft.keepass.free",
            "com.kunzisoft.keepass.libre",
            "com.kunzisoft.keepass.pro",
            "keepass2android.keepass2android",
            "keepass2android.keepass2android_nonet",
            "org.keepassxc.android",
            "com.lastpass.lpandroid",
            "com.dashlane",
            "proton.android.pass",
            "com.nordpass.android.app.vault",
            "com.samsung.android.samsungpass",
            "com.samsung.android.samsungpassautofill",
            "com.google.android.gms.credential",
            "com.callpod.android_apps.keeper",
            "com.enpass.app"
        )
        for (pkg in known) {
            assertTrue("Expected password manager: $pkg", PasswordManagers.isPasswordManager(pkg))
        }

        val benign = listOf(null, "", "   ", "com.android.settings", "com.whatsapp", "com.google.android.youtube")
        for (pkg in benign) {
            assertFalse("Expected non-password-manager: $pkg", PasswordManagers.isPasswordManager(pkg))
        }
    }

    @Test
    fun `AgentLoop never writes plaintext typed text to RunStepLog or RunLogSink`() = runTest {
        val logged = mutableListOf<RunStepLog>()
        val secretTyped = "MyPrivateMessage_4242"

        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"type #1 \\\"$secretTyped\\\"\\ndone \\\"Typed\\\"\\n\"}}]}\n\ndata: [DONE]\n\n")
        )
        server.start()
        try {
            val loop = AgentLoop(
                observer = object : ScreenObserver {
                    override suspend fun captureFrame(includeImage: Boolean) = ScreenFrame(
                        width = 1080,
                        height = 2400,
                        packageName = "com.example.chat",
                        elements = listOf(field(id = 1, hint = "Search"))
                    )
                },
                executor = object : ActionExecutor {
                    override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode) =
                        ExecutionResult(true, "Typed redacted", dryRunSimulated = true)
                },
                confirmHandler = object : ConfirmationHandler {
                    override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long) = true
                },
                providerFactory = ProviderFactory(ApiKeyLookup { null }),
                logSink = object : RunLogSink {
                    override fun append(step: RunStepLog) { logged.add(step) }
                }
            )

            val steps = loop.run(
                "type something",
                SkyTapConfig(
                    providerVendor = com.skytap.core.model.ProviderVendor.OPENAI_COMPATIBLE,
                    customBaseUrl = server.url("/v1").toString(),
                    mode = AgentMode.DRY_RUN
                )
            )
            assertTrue(steps.isNotEmpty())
            assertEquals(steps.size, logged.size)
            for (step in logged) {
                assertFalse("redactedCommand leaked typed text: ${step.redactedCommand}", step.redactedCommand.contains(secretTyped))
                assertFalse("message leaked typed text: ${step.message}", step.message.contains(secretTyped))
            }
        } finally {
            server.shutdown()
        }
    }

    // -------------------------------------------------------------------------
    // 2. Adversarial edge cases & bugs in Redactor and PasswordManagers
    // -------------------------------------------------------------------------

    @Test
    fun `BUG-13 classify pin substring falsely classifies Shipping, Shopping, and Typing fields as password`() {
        for (hint in listOf("Shipping address", "Shopping list", "Spin to win", "Typing notes")) {
            val kind = Redactor.classify("123 Main St", field(hint = hint))
            assertEquals("Benign hint '$hint' should classify as 'text', not '$kind'", "text", kind)
        }
    }

    @Test
    fun `BUG-14 scrubError fails on lowercase or uppercase Bearer and leaks Base64 plus, slash, equals tails`() {
        val lowerBearer = "Authorization: bearer eyJhbGciOiJIUzI1NiJ9.payload.signature123"
        val scrubbedLower = Redactor.scrubError(lowerBearer)
        assertFalse("Lowercase 'bearer' token leaked: $scrubbedLower", scrubbedLower.contains("eyJhbGci"))

        val upperBearer = "Authorization: BEARER tok_1234567890abcdef"
        val scrubbedUpper = Redactor.scrubError(upperBearer)
        assertFalse("Uppercase 'BEARER' token leaked: $scrubbedUpper", scrubbedUpper.contains("tok_123456"))

        val base64Bearer = "Authorization: Bearer abcdef123456+789/012345=="
        val scrubbedB64 = Redactor.scrubError(base64Bearer)
        assertFalse("Base64 Bearer tail leaked: $scrubbedB64", scrubbedB64.contains("+789/012345=="))

        val earlyPlusBearer = "Authorization: Bearer ab+cdef1234567890=="
        val scrubbedEarlyPlus = Redactor.scrubError(earlyPlusBearer)
        assertFalse("Base64 Bearer with early '+' leaked: $scrubbedEarlyPlus", scrubbedEarlyPlus.contains("cdef1234567890"))
    }

    @Test
    fun `BUG-15 scrubError misses partial, masked, or truncated keys and GeminiStreamProvider leaks truncated key on 300-char boundary`() = runTest {
        // 1. Short/partial/masked provider-echoed keys
        val partials = listOf(
            "Incorrect API key provided: sk-1234567890" to "sk-1234567890",
            "Incorrect API key provided: sk-proj-ab****yz" to "sk-proj-ab",
            "Invalid key: sk-ant-api03" to "sk-ant-api03",
            "Invalid key: AIzaSyA123456789" to "AIzaSyA123456789"
        )
        for ((msg, leak) in partials) {
            val scrubbed = Redactor.scrubError(msg, knownKeys = listOf("AIzaSyA123456789012345678901234567890"))
            assertFalse("Partial/masked key leaked [$leak] in [$scrubbed]", scrubbed.contains(leak))
        }

        // 2. Concrete provider repro: 401 body puts real Gemini key across char 284..323, truncated by .take(300)
        val realKey = "AIzaSyRealSecretKey9876543210ABCDEFGH"
        val padding = "x".repeat(284)
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(401).setBody("$padding$realKey"))
        server.start()
        try {
            val provider = GeminiStreamProvider(
                model = "gemini-2.5-flash",
                baseUrl = server.url("/v1beta").toString(),
                apiKey = realKey,
                client = OkHttpClient()
            )
            var thrown: ProviderException? = null
            try {
                provider.streamCommands(
                    PlannerRequest("hi", ScreenFrame(1080, 2400), AgentMode.DRY_RUN, 1, 4)
                ).toList()
            } catch (e: ProviderException) {
                thrown = e
            }
            val msg = thrown?.message.orEmpty()
            assertTrue("Expected ProviderException on 401", thrown != null)
            assertFalse(
                "Truncated prefix of real Gemini API key leaked in ProviderException: $msg",
                msg.contains("AIzaSyRealSecret")
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `BUG-16 scrubError misses GitHub, AWS, Groq, HuggingFace tokens and unprefixed JSON api_key fields`() {
        val cases = listOf(
            "auth failed for ghp_1234567890abcdefghijklmnop123456" to "ghp_1234",
            "aws error AKIAIOSFODNN7EXAMPLE" to "AKIAIOSFODNN7EXAMPLE",
            "groq error gsk_1234567890abcdefghijklmnop" to "gsk_1234",
            "hf error hf_1234567890abcdefghijklmnop" to "hf_1234",
            """{"api_key":"secret_vendor_token_12345678"}""" to "secret_vendor_token_12345678"
        )
        for ((raw, leak) in cases) {
            val scrubbed = Redactor.scrubError(raw)
            assertFalse("Secret [$leak] leaked in [$scrubbed]", scrubbed.contains(leak))
        }
    }

    @Test
    fun `BUG-17 OpenTarget redactedSummary leaks API keys in URLs and TypeText redactedSummary misclassifies focused password field`() {
        val urlWithGeminiKey = "https://generativelanguage.googleapis.com/v1?key=AIzaSyA12345678901234567890123456"
        val openSummary = MobileCommand.OpenTarget(urlWithGeminiKey).redactedSummary()
        assertFalse("OpenTarget.redactedSummary leaked API key: $openSummary", openSummary.contains("AIzaSyA"))

        val focusedPw = listOf(field(id = 1, hint = "Password", isPassword = true, focused = true))
        val typeSummary = MobileCommand.TypeText("hunter2").redactedSummary(focusedPw)
        assertTrue(
            "TypeText.redactedSummary should classify focused password field as 'password', got: $typeSummary",
            typeSummary.contains(": password]")
        )
    }

    @Test
    fun `BUG-18 classify misses multilingual and obfuscated password hints and embedded or double-spaced card numbers`() {
        for (hint in listOf("Mot de passe", "Contraseña", "Passwort", "كلمة المرور", "Pass\u200Bword", "P\u0430ssword")) {
            assertEquals("Expected password for hint '$hint'", "password", Redactor.classify("secret", field(hint = hint)))
        }

        assertEquals("Double-spaced card should classify as card", "card", Redactor.classify("4111  1111  1111  1111", null))
        assertEquals("Embedded card in message should classify as card", "card", Redactor.classify("My card is 4111 1111 1111 1111", null))
    }

    @Test
    fun `BUG-19 PasswordManagers misses real Enpass Play Store ID, 1Password variant, other vaults, and 2FA authenticators`() {
        val missingPackages = listOf(
            "io.enpass.app",                            // Actual Enpass Play Store package (code has com.enpass.app)
            "com.1password.android",
            "com.dashlane.authenticator",
            "com.roboform.android",
            "com.zoho.vault",
            "com.safeincloud",
            "com.google.android.apps.authenticator2",   // Google Authenticator
            "com.azure.authenticator",                  // Microsoft Authenticator
            "com.authy.authy",                          // Authy
            "com.beemdevelopment.aegis",                // Aegis 2FA
            "com.yubico.yubioath",                      // Yubico Authenticator
            "com.duosecurity.duomobile",                // Duo Mobile
            "com.android.credentialmanager"             // Android 14+ Credential Manager
        )
        for (pkg in missingPackages) {
            assertTrue("Expected PasswordManagers to detect '$pkg'", PasswordManagers.isPasswordManager(pkg))
        }
    }
}
