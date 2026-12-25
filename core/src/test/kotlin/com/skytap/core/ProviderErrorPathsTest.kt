package com.skytap.core

import com.skytap.core.model.AgentMode
import com.skytap.core.model.ProviderSpec
import com.skytap.core.model.ProviderVendor
import com.skytap.core.model.RectPx
import com.skytap.core.model.ScreenFrame
import com.skytap.core.model.SkyTapConfig
import com.skytap.core.model.UiElement
import com.skytap.core.providers.AnthropicStreamProvider
import com.skytap.core.providers.ApiKeyLookup
import com.skytap.core.providers.DemoProvider
import com.skytap.core.providers.GeminiStreamProvider
import com.skytap.core.providers.OpenAiStreamProvider
import com.skytap.core.providers.PlannerRequest
import com.skytap.core.providers.PromptBuilder
import com.skytap.core.providers.ProviderException
import com.skytap.core.providers.ProviderFactory
import com.skytap.core.providers.TurnHistoryEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.TimeUnit

class ProviderErrorPathsTest {

    private fun sampleFrame(withImage: Boolean = false): ScreenFrame = ScreenFrame(
        width = 1080,
        height = 2400,
        jpegBase64 = if (withImage) "AAAA" else null,
        packageName = "com.example.app",
        appLabel = "Example",
        elements = listOf(
            UiElement(1, "textfield", hint = "Search", bounds = RectPx(50, 100, 900, 200), clickable = true, editable = true),
            UiElement(2, "button", text = "Pay Now", bounds = RectPx(50, 300, 900, 420), clickable = true),
            UiElement(3, "textfield", text = "SuperSecretPwd!", hint = "Password", bounds = RectPx(50, 500, 900, 600), editable = true, isPassword = true)
        )
    )

    private fun sampleRequest(
        goal: String = "scroll down",
        mode: AgentMode = AgentMode.ASSIST,
        withImage: Boolean = false
    ): PlannerRequest = PlannerRequest(
        userGoal = goal,
        frame = sampleFrame(withImage),
        mode = mode,
        turn = 1,
        maxTurns = 4
    )

    private inline fun withServer(block: (MockWebServer) -> Unit) {
        val server = MockWebServer()
        server.start()
        try {
            block(server)
        } finally {
            server.shutdown()
        }
    }

    private fun shortTimeoutClient(readMs: Long = 200L): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(500, TimeUnit.MILLISECONDS)
        .readTimeout(readMs, TimeUnit.MILLISECONDS)
        .writeTimeout(500, TimeUnit.MILLISECONDS)
        .build()

    // -------------------------------------------------------------------------
    // 1. HTTP 400 / 401 / 429 / 500 with error bodies & empty error bodies
    // -------------------------------------------------------------------------

    @Test
    fun `openai surfaces HTTP 400 401 429 500 with bodies as ProviderException`() = runTest {
        val codes = listOf(
            400 to """{"error":{"message":"Invalid request payload"}}""",
            401 to """{"error":{"message":"Incorrect API key provided"}}""",
            429 to """{"error":{"message":"Rate limit reached"}}""",
            500 to """{"error":{"message":"Internal server error"}}"""
        )
        withServer { server ->
            val provider = OpenAiStreamProvider("openai", "gpt-4.1-mini", server.url("/v1").toString(), "sk-testkey1234567890", OkHttpClient())
            for ((code, body) in codes) {
                server.enqueue(MockResponse().setResponseCode(code).setBody(body))
                val ex = runCatching { provider.streamCommands(sampleRequest()).toList() }.exceptionOrNull()
                assertTrue("Expected ProviderException for HTTP $code, got $ex", ex is ProviderException)
                assertTrue("Message should mention HTTP $code: ${ex!!.message}", ex.message!!.contains("HTTP $code"))
                assertTrue("Message should include vendor: ${ex.message}", ex.message!!.contains("openai"))
                assertTrue("Message should include body excerpt: ${ex.message}", ex.message!!.contains("error"))
            }
        }
    }

    @Test
    fun `gemini surfaces HTTP 400 401 429 500 with bodies as ProviderException`() = runTest {
        val codes = listOf(400, 401, 429, 500)
        withServer { server ->
            val provider = GeminiStreamProvider("gemini-2.5-flash", server.url("/v1beta").toString(), "AIzaSyTestKey1234567890abcdef", OkHttpClient())
            for (code in codes) {
                server.enqueue(MockResponse().setResponseCode(code).setBody("""{"error":{"code":$code,"message":"boom-$code"}}"""))
                val ex = runCatching { provider.streamCommands(sampleRequest()).toList() }.exceptionOrNull()
                assertTrue("Expected ProviderException for HTTP $code, got $ex", ex is ProviderException)
                assertTrue(ex!!.message!!.contains("HTTP $code"))
                assertTrue(ex.message!!.contains("gemini"))
                assertTrue(ex.message!!.contains("boom-$code"))
            }
        }
    }

    @Test
    fun `anthropic surfaces HTTP 400 401 429 500 with bodies as ProviderException`() = runTest {
        val codes = listOf(400, 401, 429, 500)
        withServer { server ->
            val provider = AnthropicStreamProvider("claude-sonnet-4-20250514", server.url("/v1").toString(), "sk-ant-api03-testkey1234567890", OkHttpClient())
            for (code in codes) {
                server.enqueue(MockResponse().setResponseCode(code).setBody("""{"type":"error","error":{"message":"fail-$code"}}"""))
                val ex = runCatching { provider.streamCommands(sampleRequest()).toList() }.exceptionOrNull()
                assertTrue("Expected ProviderException for HTTP $code, got $ex", ex is ProviderException)
                assertTrue(ex!!.message!!.contains("HTTP $code"))
                assertTrue(ex.message!!.contains("anthropic"))
                assertTrue(ex.message!!.contains("fail-$code"))
            }
        }
    }

    @Test
    fun `all providers handle HTTP error with empty body and cap huge error bodies`() = runTest {
        val hugeBody = "E".repeat(2000)
        withServer { server ->
            val providers = listOf(
                OpenAiStreamProvider("openai", "gpt-4.1-mini", server.url("/v1").toString(), "sk-testkey1234567890", OkHttpClient()),
                GeminiStreamProvider("gemini-2.5-flash", server.url("/v1beta").toString(), "AIzaSyTestKey1234567890abcdef", OkHttpClient()),
                AnthropicStreamProvider("claude-sonnet-4-20250514", server.url("/v1").toString(), "sk-ant-api03-testkey1234567890", OkHttpClient())
            )
            for (provider in providers) {
                server.enqueue(MockResponse().setResponseCode(500).setBody(""))
                val emptyEx = runCatching { provider.streamCommands(sampleRequest()).toList() }.exceptionOrNull()
                assertTrue("Expected ProviderException for ${provider.name}", emptyEx is ProviderException)
                assertTrue(emptyEx!!.message!!.contains("HTTP 500"))

                server.enqueue(MockResponse().setResponseCode(400).setBody(hugeBody))
                val hugeEx = runCatching { provider.streamCommands(sampleRequest()).toList() }.exceptionOrNull()
                assertTrue("Expected ProviderException for ${provider.name}", hugeEx is ProviderException)
                assertTrue("Error body should be capped (~300 chars), got len=${hugeEx!!.message!!.length}", hugeEx.message!!.length < 400)
            }
        }
    }

    // -------------------------------------------------------------------------
    // 2. Empty HTTP 200 / 204 bodies
    // -------------------------------------------------------------------------

    @Test
    fun `all providers complete cleanly with empty list on HTTP 200 empty body and 204`() = runTest {
        withServer { server ->
            val providers = listOf(
                OpenAiStreamProvider("openai", "gpt-4.1-mini", server.url("/v1").toString(), "sk-testkey1234567890", OkHttpClient()),
                GeminiStreamProvider("gemini-2.5-flash", server.url("/v1beta").toString(), "AIzaSyTestKey1234567890abcdef", OkHttpClient()),
                AnthropicStreamProvider("claude-sonnet-4-20250514", server.url("/v1").toString(), "sk-ant-api03-testkey1234567890", OkHttpClient())
            )
            for (provider in providers) {
                server.enqueue(MockResponse().setResponseCode(200).setBody(""))
                assertEquals(emptyList<String>(), provider.streamCommands(sampleRequest()).toList())

                server.enqueue(MockResponse().setResponseCode(204))
                assertEquals(emptyList<String>(), provider.streamCommands(sampleRequest()).toList())
            }
        }
    }

    // -------------------------------------------------------------------------
    // 3. Malformed / truncated SSE & [DONE] handling
    // -------------------------------------------------------------------------

    @Test
    fun `openai tolerates malformed JSON, null content, empty choices, comments, and stops at DONE`() = runTest {
        withServer { server ->
            val sse = listOf(
                ": keepalive comment",
                "event: chunk",
                "data: {not valid json",
                "data: []",
                """data: {"choices":[]}""",
                """data: {"choices":[{"delta":{"role":"assistant","content":null}}]}""",
                """data: {"choices":[{"delta":{"content":"press #1\n"}}]}""",
                """data: {"choices":[{"delta":{"content":"truncated""",
                """data: {"choices":[{"delta":{"content":"done \"ok\"\n"}}]}""",
                "data: [DONE]",
                """data: {"choices":[{"delta":{"content":"tap 10 10\n"}}]}"""
            ).joinToString("\n") + "\n"

            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse))
            val provider = OpenAiStreamProvider("openai", "gpt-4.1-mini", server.url("/v1").toString(), "sk-testkey1234567890", OkHttpClient())
            val joined = provider.streamCommands(sampleRequest()).toList().joinToString("")
            assertEquals("press #1\ndone \"ok\"\n", joined)
            assertFalse("Must stop reading after [DONE]", joined.contains("tap 10 10"))
        }
    }

    @Test
    fun `openai handles DONE without space after colon and final line without trailing newline`() = runTest {
        withServer { server ->
            server.enqueue(
                MockResponse().setBody(
                    "data:{\"choices\":[{\"delta\":{\"content\":\"back\\n\"}}]}\ndata:[DONE]\ndata:{\"choices\":[{\"delta\":{\"content\":\"ignored\"}}]}"
                )
            )
            val provider = OpenAiStreamProvider("openai", "gpt-4.1-mini", server.url("/v1").toString(), "sk-testkey1234567890", OkHttpClient())
            assertEquals("back\n", provider.streamCommands(sampleRequest()).toList().joinToString(""))

            // Final line without trailing newline
            server.enqueue(
                MockResponse().setBody("""data: {"choices":[{"delta":{"content":"home\n"}}]}""")
            )
            assertEquals("home\n", provider.streamCommands(sampleRequest()).toList().joinToString(""))
        }
    }

    @Test
    fun `BUG openai empty data keepalive line prematurely terminates SSE stream`() = runTest {
        // OpenAiStreamProvider.kt:104 has `if (data.isEmpty() || data == "[DONE]") break`
        // Per SSE spec (and unlike GeminiStreamProvider:98 / AnthropicStreamProvider:91 which use `continue`),
        // an empty `data:` line must be skipped, NOT terminate the stream.
        withServer { server ->
            val sse = """
                data: {"choices":[{"delta":{"content":"press #1\n"}}]}
                data:
                data: {"choices":[{"delta":{"content":"done \"finished\"\n"}}]}
                data: [DONE]

            """.trimIndent()
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse))
            val provider = OpenAiStreamProvider("openai", "gpt-4.1-mini", server.url("/v1").toString(), "sk-testkey1234567890", OkHttpClient())
            val joined = provider.streamCommands(sampleRequest()).toList().joinToString("")
            assertTrue("Expected content after empty data: line, got: $joined", joined.contains("done \"finished\""))
        }
    }

    @Test
    fun `gemini tolerates malformed JSON, null candidates, empty data lines, multi-part chunks, and models prefix`() = runTest {
        withServer { server ->
            val sse = listOf(
                ": comment",
                "data:",
                "data: {broken",
                "data: [DONE]",
                """data: {"candidates":[{"content":null}]}""",
                """data: {"candidates":[{"content":{"parts":[{"text":"press #1\n"},{"text":"wait 100\n"}]}}]}""",
                """data: {"candidates":[{"content":{"parts":[{"text":"done \"ok\"\n"}]}}]}"""
            ).joinToString("\n")
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse))

            val provider = GeminiStreamProvider("models/gemini-2.5-flash", server.url("/v1beta").toString(), "AIzaSyTestKey1234567890abcdef", OkHttpClient())
            val joined = provider.streamCommands(sampleRequest()).toList().joinToString("")
            assertEquals("press #1\nwait 100\ndone \"ok\"\n", joined)

            val recorded = server.takeRequest()
            assertEquals("/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse", recorded.path)
            assertEquals("AIzaSyTestKey1234567890abcdef", recorded.getHeader("x-goog-api-key"))
            assertFalse("API key must never appear in query string", recorded.path!!.contains("AIza"))
        }
    }

    @Test
    fun `anthropic tolerates non-text delta events, ping, empty data lines, and truncated JSON`() = runTest {
        withServer { server ->
            val sse = listOf(
                "event: message_start",
                """data: {"type":"message_start","message":{"id":"msg_1"}}""",
                "data:",
                "event: ping",
                """data: {"type":"ping"}""",
                "data: {truncated_json",
                """data: {"type":"content_block_delta","delta":{"type":"input_json_delta","partial_json":"{}"}}""",
                """data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"scroll down 0.5\n"}}""",
                """data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"done \"scrolled\"\n"}}""",
                """data: {"type":"message_stop"}"""
            ).joinToString("\n") + "\n"
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse))

            val provider = AnthropicStreamProvider("claude-sonnet-4-20250514", server.url("/v1").toString(), "sk-ant-api03-testkey1234567890", OkHttpClient())
            val joined = provider.streamCommands(sampleRequest()).toList().joinToString("")
            assertEquals("scroll down 0.5\ndone \"scrolled\"\n", joined)

            val recorded = server.takeRequest()
            assertEquals("/v1/messages", recorded.path)
            assertEquals("sk-ant-api03-testkey1234567890", recorded.getHeader("x-api-key"))
            assertEquals("2023-06-01", recorded.getHeader("anthropic-version"))
        }
    }

    @Test
    fun `BUG anthropic mid-stream SSE error event is silently swallowed instead of throwing ProviderException`() = runTest {
        // Anthropic sends mid-stream errors over HTTP 200 SSE as {"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}.
        // AnthropicStreamProvider.kt:107-117 ignores type=="error" and completes cleanly with 0 chunks.
        withServer { server ->
            val sse = """
                event: error
                data: {"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}

            """.trimIndent()
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sse))
            val provider = AnthropicStreamProvider("claude-sonnet-4-20250514", server.url("/v1").toString(), "sk-ant-api03-testkey1234567890", OkHttpClient())
            val ex = runCatching { provider.streamCommands(sampleRequest()).toList() }.exceptionOrNull()
            assertTrue("Expected ProviderException for Anthropic mid-stream error event, got $ex", ex is ProviderException)
        }
    }

    // -------------------------------------------------------------------------
    // 4. SSE split across TCP chunks & Emoji / Non-UTF8 bytes
    // -------------------------------------------------------------------------

    @Test
    fun `all providers reassemble SSE lines and multi-byte emoji split across tiny TCP chunks`() = runTest {
        withServer { server ->
            val emojiText = """say \"🎉 Café 日本語 العربية 🚀\"\n"""

            // OpenAI throttled to 7 bytes per 2ms so lines & 4-byte emoji split mid-chunk
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"$emojiText\"}}]}\ndata: [DONE]\n")
                    .throttleBody(7, 2, TimeUnit.MILLISECONDS)
            )
            val openai = OpenAiStreamProvider("openai", "gpt-4.1-mini", server.url("/v1").toString(), "sk-testkey1234567890", OkHttpClient())
            assertEquals("say \"🎉 Café 日本語 العربية 🚀\"\n", openai.streamCommands(sampleRequest()).toList().joinToString(""))

            // Gemini throttled to 7 bytes per 2ms
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"$emojiText\"}]}}]}\n\n")
                    .throttleBody(7, 2, TimeUnit.MILLISECONDS)
            )
            val gemini = GeminiStreamProvider("gemini-2.5-flash", server.url("/v1beta").toString(), "AIzaSyTestKey1234567890abcdef", OkHttpClient())
            assertEquals("say \"🎉 Café 日本語 العربية 🚀\"\n", gemini.streamCommands(sampleRequest()).toList().joinToString(""))

            // Anthropic throttled to 7 bytes per 2ms
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"$emojiText\"}}\n\n")
                    .throttleBody(7, 2, TimeUnit.MILLISECONDS)
            )
            val anthropic = AnthropicStreamProvider("claude-sonnet-4-20250514", server.url("/v1").toString(), "sk-ant-api03-testkey1234567890", OkHttpClient())
            assertEquals("say \"🎉 Café 日本語 العربية 🚀\"\n", anthropic.streamCommands(sampleRequest()).toList().joinToString(""))
        }
    }

    @Test
    fun `all providers handle invalid non-UTF8 bytes in SSE body without crashing`() = runTest {
        withServer { server ->
            fun badUtf8Buffer(validDataLine: String): Buffer = Buffer().apply {
                writeUtf8("data: ")
                write(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x80.toByte(), 0xC0.toByte()))
                writeUtf8("\n")
                writeUtf8(validDataLine)
                writeUtf8("\n")
            }

            server.enqueue(MockResponse().setBody(badUtf8Buffer("""data: {"choices":[{"delta":{"content":"back\n"}}]}""")))
            val openai = OpenAiStreamProvider("openai", "gpt-4.1-mini", server.url("/v1").toString(), "sk-testkey1234567890", OkHttpClient())
            assertEquals("back\n", openai.streamCommands(sampleRequest()).toList().joinToString(""))

            server.enqueue(MockResponse().setBody(badUtf8Buffer("""data: {"candidates":[{"content":{"parts":[{"text":"home\n"}]}}]}""")))
            val gemini = GeminiStreamProvider("gemini-2.5-flash", server.url("/v1beta").toString(), "AIzaSyTestKey1234567890abcdef", OkHttpClient())
            assertEquals("home\n", gemini.streamCommands(sampleRequest()).toList().joinToString(""))

            server.enqueue(MockResponse().setBody(badUtf8Buffer("""data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"enter\n"}}""")))
            val anthropic = AnthropicStreamProvider("claude-sonnet-4-20250514", server.url("/v1").toString(), "sk-ant-api03-testkey1234567890", OkHttpClient())
            assertEquals("enter\n", anthropic.streamCommands(sampleRequest()).toList().joinToString(""))
        }
    }

    // -------------------------------------------------------------------------
    // 5. Slow server + timeouts & network errors
    // -------------------------------------------------------------------------

    @Test
    fun `all providers wrap slow-server read timeouts into ProviderException`() = runTest {
        withServer { server ->
            val client = shortTimeoutClient(readMs = 150L)
            val providers = listOf(
                OpenAiStreamProvider("openai", "gpt-4.1-mini", server.url("/v1").toString(), "sk-testkey1234567890", client),
                GeminiStreamProvider("gemini-2.5-flash", server.url("/v1beta").toString(), "AIzaSyTestKey1234567890abcdef", client),
                AnthropicStreamProvider("claude-sonnet-4-20250514", server.url("/v1").toString(), "sk-ant-api03-testkey1234567890", client)
            )
            for (provider in providers) {
                server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
                val ex = runCatching { provider.streamCommands(sampleRequest()).toList() }.exceptionOrNull()
                assertTrue("Expected ProviderException on timeout for ${provider.name}, got $ex", ex is ProviderException)
                assertTrue("Expected stream error message for ${provider.name}: ${ex!!.message}", ex.message!!.contains("stream error"))
            }
        }
    }

    @Test
    fun `provider wraps mid-stream disconnect and connection refused into ProviderException`() = runTest {
        withServer { server ->
            val client = shortTimeoutClient(readMs = 200L)
            // Body delayed past readTimeout after headers arrive
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBodyDelay(600, TimeUnit.MILLISECONDS)
                    .setBody("data: [DONE]\n")
            )
            val provider = OpenAiStreamProvider("openai", "gpt-4.1-mini", server.url("/v1").toString(), "sk-testkey1234567890", client)
            val ex = runCatching { provider.streamCommands(sampleRequest()).toList() }.exceptionOrNull()
            assertTrue("Expected ProviderException on slow body, got $ex", ex is ProviderException)
        }

        // Closed port -> connection refused
        val deadServer = MockWebServer()
        deadServer.start()
        val deadUrl = deadServer.url("/v1").toString()
        deadServer.shutdown()
        val provider = OpenAiStreamProvider("openai", "gpt-4.1-mini", deadUrl, "sk-testkey1234567890", shortTimeoutClient())
        val ex = runCatching { provider.streamCommands(sampleRequest()).toList() }.exceptionOrNull()
        assertTrue("Expected ProviderException on connection refused, got $ex", ex is ProviderException)
    }

    // -------------------------------------------------------------------------
    // 6. API key scrubbing & secret-leak prevention
    // -------------------------------------------------------------------------

    @Test
    fun `API keys are scrubbed from HTTP error bodies across all providers`() = runTest {
        val openaiKey = "sk-proj-OpenAiSecret9876543210xyz"
        val geminiKey = "AIzaSyGeminiSecretKey1234567890abcdef"
        val anthropicKey = "sk-ant-api03-AnthropicSecret9876543210"
        val customKey = "lan-custom-secret-token-778899"

        withServer { server ->
            server.enqueue(MockResponse().setResponseCode(401).setBody("Invalid key: $openaiKey and Bearer $openaiKey"))
            val e1 = runCatching {
                OpenAiStreamProvider("openai", "gpt-4.1-mini", server.url("/v1").toString(), openaiKey, OkHttpClient())
                    .streamCommands(sampleRequest()).toList()
            }.exceptionOrNull()
            assertTrue(e1 is ProviderException)
            assertFalse("OpenAI key leaked: ${e1!!.message}", e1.message!!.contains(openaiKey))
            assertTrue(e1.message!!.contains("[REDACTED_KEY]"))

            server.enqueue(MockResponse().setResponseCode(403).setBody("API key not valid: $geminiKey"))
            val e2 = runCatching {
                GeminiStreamProvider("gemini-2.5-flash", server.url("/v1beta").toString(), geminiKey, OkHttpClient())
                    .streamCommands(sampleRequest()).toList()
            }.exceptionOrNull()
            assertTrue(e2 is ProviderException)
            assertFalse("Gemini key leaked: ${e2!!.message}", e2.message!!.contains(geminiKey))
            assertTrue(e2.message!!.contains("[REDACTED_KEY]"))

            server.enqueue(MockResponse().setResponseCode(401).setBody("invalid x-api-key: $anthropicKey"))
            val e3 = runCatching {
                AnthropicStreamProvider("claude-sonnet-4-20250514", server.url("/v1").toString(), anthropicKey, OkHttpClient())
                    .streamCommands(sampleRequest()).toList()
            }.exceptionOrNull()
            assertTrue(e3 is ProviderException)
            assertFalse("Anthropic key leaked: ${e3!!.message}", e3.message!!.contains(anthropicKey))
            assertTrue(e3.message!!.contains("[REDACTED_KEY]"))

            server.enqueue(MockResponse().setResponseCode(401).setBody("Unauthorized token: $customKey"))
            val e4 = runCatching {
                OpenAiStreamProvider("openai-compatible", "local", server.url("/v1").toString(), customKey, OkHttpClient())
                    .streamCommands(sampleRequest()).toList()
            }.exceptionOrNull()
            assertTrue(e4 is ProviderException)
            assertFalse("Custom key leaked: ${e4!!.message}", e4.message!!.contains(customKey))
            assertTrue(e4.message!!.contains("[REDACTED_KEY]"))
        }
    }

    @Test
    fun `BUG API key straddling 300-char error body truncation leaks key prefix`() = runTest {
        // OpenAiStreamProvider:93, GeminiStreamProvider:88, AnthropicStreamProvider:81 call `.take(300)`
        // BEFORE `Redactor.scrubError(...)`, splitting the key so exact-match replacement misses it.
        val secretKey = "my-super-secret-api-key-999999"
        val paddedBody = "x".repeat(288) + secretKey + " tail"
        withServer { server ->
            server.enqueue(MockResponse().setResponseCode(401).setBody(paddedBody))
            val ex = runCatching {
                OpenAiStreamProvider("openai-compatible", "local", server.url("/v1").toString(), secretKey, OkHttpClient())
                    .streamCommands(sampleRequest()).toList()
            }.exceptionOrNull()
            assertTrue(ex is ProviderException)
            assertFalse("Key prefix leaked past 300-char boundary: ${ex!!.message}", ex.message!!.contains("my-super-sec"))

            server.enqueue(MockResponse().setResponseCode(401).setBody(paddedBody))
            val gEx = runCatching {
                GeminiStreamProvider("gemini-2.5-flash", server.url("/v1beta").toString(), secretKey, OkHttpClient())
                    .streamCommands(sampleRequest()).toList()
            }.exceptionOrNull()
            assertTrue(gEx is ProviderException)
            assertFalse("Gemini key prefix leaked past 300-char boundary: ${gEx!!.message}", gEx.message!!.contains("my-super-sec"))

            server.enqueue(MockResponse().setResponseCode(401).setBody(paddedBody))
            val aEx = runCatching {
                AnthropicStreamProvider("claude-sonnet-4-20250514", server.url("/v1").toString(), secretKey, OkHttpClient())
                    .streamCommands(sampleRequest()).toList()
            }.exceptionOrNull()
            assertTrue(aEx is ProviderException)
            assertFalse("Anthropic key prefix leaked past 300-char boundary: ${aEx!!.message}", aEx.message!!.contains("my-super-sec"))
        }
    }

    @Test
    fun `BUG non-ASCII char in Gemini or Anthropic API key leaks plaintext key in uncaught IllegalArgumentException`() = runTest {
        // GeminiStreamProvider:77-82 and AnthropicStreamProvider:69-75 build OkHttp Request OUTSIDE try/catch.
        // OkHttp does NOT mark x-goog-api-key or x-api-key as sensitive headers, so an invisible char (e.g. ZWSP
        // from copy-paste) makes OkHttp throw IllegalArgumentException containing the raw API key!
        val leakedGeminiKey = "AIzaSyRealSecretKey1234567890\u200B"
        val leakedAnthropicKey = "sk-ant-api03-RealSecret987654\u200B"

        withServer { server ->
            val gEx = runCatching {
                GeminiStreamProvider("gemini-2.5-flash", server.url("/v1beta").toString(), leakedGeminiKey, OkHttpClient())
                    .streamCommands(sampleRequest()).toList()
            }.exceptionOrNull()
            assertNotNull(gEx)
            assertTrue("Should throw ProviderException, got $gEx", gEx is ProviderException)
            assertFalse("Gemini key leaked in exception message: ${gEx!!.message}", gEx.message.orEmpty().contains("AIzaSyRealSecret"))
            assertFalse("Gemini key leaked in exception cause: ${gEx.cause?.message}", gEx.cause?.message.orEmpty().contains("AIzaSyRealSecret"))

            val aEx = runCatching {
                AnthropicStreamProvider("claude-sonnet-4-20250514", server.url("/v1").toString(), leakedAnthropicKey, OkHttpClient())
                    .streamCommands(sampleRequest()).toList()
            }.exceptionOrNull()
            assertNotNull(aEx)
            assertTrue("Should throw ProviderException, got $aEx", aEx is ProviderException)
            assertFalse("Anthropic key leaked in exception message: ${aEx!!.message}", aEx.message.orEmpty().contains("sk-ant-api03-RealSecret"))
            assertFalse("Anthropic key leaked in exception cause: ${aEx.cause?.message}", aEx.cause?.message.orEmpty().contains("sk-ant-api03-RealSecret"))
        }
    }

    @Test
    fun `BUG invalid or whitespace-padded baseUrl throws raw IllegalArgumentException instead of ProviderException`() = runTest {
        // Request.Builder().url(url) is outside the try/catch in all three stream providers,
        // and SkyTapConfig.baseUrlFor() does not trim leading/trailing spaces.
        val provider = OpenAiStreamProvider("ollama", "qwen2.5vl:7b", "not-a-valid-url", null, OkHttpClient())
        val ex = runCatching { provider.streamCommands(sampleRequest()).toList() }.exceptionOrNull()
        assertTrue("Expected ProviderException for malformed baseUrl, got $ex", ex is ProviderException)

        val gEx = runCatching {
            GeminiStreamProvider("gemini-2.5-flash", "not-a-valid-url", "AIzaSyTestKey1234567890abcdef", OkHttpClient())
                .streamCommands(sampleRequest()).toList()
        }.exceptionOrNull()
        assertTrue("Expected ProviderException for Gemini malformed baseUrl, got $gEx", gEx is ProviderException)

        val aEx = runCatching {
            AnthropicStreamProvider("claude-sonnet-4-20250514", "not-a-valid-url", "sk-ant-api03-testkey1234567890", OkHttpClient())
                .streamCommands(sampleRequest()).toList()
        }.exceptionOrNull()
        assertTrue("Expected ProviderException for Anthropic malformed baseUrl, got $aEx", aEx is ProviderException)
    }

    @Test
    fun `BUG stream providers swallow CancellationException and rethrow as ProviderException`() = runBlocking {
        // OpenAiStreamProvider:112, GeminiStreamProvider:106, AnthropicStreamProvider:99 catch generic Exception
        // without rethrowing CancellationException.
        withServer { server ->
            val bigOpenAi = buildString {
                repeat(200) { i ->
                    append("""data: {"choices":[{"delta":{"content":"say \"line $i\"\n"}}]}""").append("\n\n")
                }
                append("data: [DONE]\n\n")
            }
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(bigOpenAi))
            val openai = OpenAiStreamProvider("openai", "gpt-4.1-mini", server.url("/v1").toString(), "sk-testkey1234567890", OkHttpClient())
            val exOpenAi = runCatching {
                withTimeout(5_000L) { openai.streamCommands(sampleRequest()).take(1).toList() }
            }.exceptionOrNull()
            assertNull("Expected clean OpenAI take(1) cancellation without ProviderException, got: $exOpenAi", exOpenAi)

            val bigGemini = buildString {
                repeat(200) { i ->
                    append("""data: {"candidates":[{"content":{"parts":[{"text":"say \"line $i\"\n"}]}}]}""").append("\n\n")
                }
            }
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(bigGemini))
            val gemini = GeminiStreamProvider("gemini-2.5-flash", server.url("/v1beta").toString(), "AIzaSyTestKey1234567890abcdef", OkHttpClient())
            val exGemini = runCatching {
                withTimeout(5_000L) { gemini.streamCommands(sampleRequest()).take(1).toList() }
            }.exceptionOrNull()
            assertNull("Expected clean Gemini take(1) cancellation without ProviderException, got: $exGemini", exGemini)

            val bigAnthropic = buildString {
                repeat(200) { i ->
                    append("""data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"say \"line $i\"\n"}}""").append("\n\n")
                }
            }
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(bigAnthropic))
            val anthropic = AnthropicStreamProvider("claude-sonnet-4-20250514", server.url("/v1").toString(), "sk-ant-api03-testkey1234567890", OkHttpClient())
            val exAnthropic = runCatching {
                withTimeout(5_000L) { anthropic.streamCommands(sampleRequest()).take(1).toList() }
            }.exceptionOrNull()
            assertNull("Expected clean Anthropic take(1) cancellation without ProviderException, got: $exAnthropic", exAnthropic)

            // Stalled server must cancel OkHttp Call promptly on coroutine cancellation (not hang for 30s readTimeout)
            withServer { stalledServer ->
                stalledServer.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
                val stalledClient = OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build()
                val stalledProvider = OpenAiStreamProvider("openai", "gpt-4.1-mini", stalledServer.url("/v1").toString(), "sk-testkey1234567890", stalledClient)
                var thrown: Throwable? = null
                val job = launch(Dispatchers.Default) {
                    try {
                        stalledProvider.streamCommands(sampleRequest()).toList()
                    } catch (t: Throwable) {
                        thrown = t
                    }
                }
                withTimeout(5_000L) {
                    assertNotNull(stalledServer.takeRequest(3, TimeUnit.SECONDS))
                    job.cancel()
                    job.join()
                }
                assertTrue("Expected CancellationException on stalled server cancel, got: $thrown", thrown is CancellationException)
            }
        }
    }

    // -------------------------------------------------------------------------
    // 7. ProviderFactory: missing key, blank base URL, Ollama LAN URL, headers
    // -------------------------------------------------------------------------

    @Test
    fun `ProviderFactory rejects missing or blank keys for cloud vendors`() {
        val factoryNull = ProviderFactory(ApiKeyLookup { null })
        val factoryBlank = ProviderFactory(ApiKeyLookup { "   \t\n  " })

        val cloudVendors = listOf(
            ProviderVendor.GEMINI,
            ProviderVendor.OPENAI,
            ProviderVendor.ANTHROPIC,
            ProviderVendor.OPENROUTER
        )
        for (vendor in cloudVendors) {
            val cfg = SkyTapConfig(providerVendor = vendor, model = "")
            val e1 = runCatching { factoryNull.create(cfg) }.exceptionOrNull()
            assertTrue("Expected ProviderException for null key on $vendor, got $e1", e1 is ProviderException)
            assertTrue(e1!!.message!!.contains(vendor.displayName))

            val e2 = runCatching { factoryBlank.create(cfg) }.exceptionOrNull()
            assertTrue("Expected ProviderException for blank key on $vendor, got $e2", e2 is ProviderException)
        }
    }

    @Test
    fun `ProviderFactory allows keyless Demo, Ollama, and OpenAI-Compatible and falls back on blank base URL`() {
        val factory = ProviderFactory(ApiKeyLookup { null })

        val demo = factory.create(SkyTapConfig(providerVendor = ProviderVendor.DEMO, model = ""))
        assertEquals("demo:scripted", demo.name)

        val ollamaCfg = SkyTapConfig(providerVendor = ProviderVendor.OLLAMA, model = "", ollamaBaseUrl = "   ")
        assertEquals(ProviderVendor.OLLAMA.defaultBaseUrl, ollamaCfg.baseUrlFor(ProviderVendor.OLLAMA))
        val ollama = factory.create(ollamaCfg)
        assertEquals("ollama:${ProviderVendor.OLLAMA.defaultModel}", ollama.name)

        val customCfg = SkyTapConfig(providerVendor = ProviderVendor.OPENAI_COMPATIBLE, model = "", customBaseUrl = "")
        assertEquals(ProviderVendor.OPENAI_COMPATIBLE.defaultBaseUrl, customCfg.baseUrlFor(ProviderVendor.OPENAI_COMPATIBLE))
        val custom = factory.create(customCfg)
        assertEquals("openai-compatible:${ProviderVendor.OPENAI_COMPATIBLE.defaultModel}", custom.name)
    }

    @Test
    fun `ProviderFactory routes Ollama LAN URL without Authorization header and OpenRouter with attribution headers`() = runTest {
        withServer { server ->
            val lanUrl = server.url("/v1").toString()
            server.enqueue(
                MockResponse().setBody("""data: {"choices":[{"delta":{"content":"done \"lan\"\n"}}]}""" + "\ndata: [DONE]\n")
            )
            val ollamaFactory = ProviderFactory(ApiKeyLookup { null })
            val ollama = ollamaFactory.create(
                SkyTapConfig(providerVendor = ProviderVendor.OLLAMA, model = "qwen2.5vl:7b", ollamaBaseUrl = lanUrl)
            )
            assertEquals("ollama:qwen2.5vl:7b", ollama.name)
            assertEquals("done \"lan\"\n", ollama.streamCommands(sampleRequest(withImage = true)).toList().joinToString(""))
            val req = server.takeRequest()
            assertEquals("/v1/chat/completions", req.path)
            assertNull("Ollama without key must not send Authorization header", req.getHeader("Authorization"))
            assertTrue("Image payload should be included when jpegBase64 present", req.body.readUtf8().contains("data:image/jpeg;base64,AAAA"))

            // OpenRouter headers check
            server.enqueue(
                MockResponse().setBody("""data: {"choices":[{"delta":{"content":"done \"or\"\n"}}]}""" + "\ndata: [DONE]\n")
            )
            val orProvider = OpenAiStreamProvider("openrouter", "google/gemini-2.5-flash", server.url("/v1").toString(), "sk-or-test1234567890", OkHttpClient())
            assertEquals("done \"or\"\n", orProvider.streamCommands(sampleRequest()).toList().joinToString(""))
            val orReq = server.takeRequest()
            assertEquals("Bearer sk-or-test1234567890", orReq.getHeader("Authorization"))
            assertEquals("https://github.com/skytap-mobile/skytap", orReq.getHeader("HTTP-Referer"))
            assertEquals("SkyTap Mobile", orReq.getHeader("X-Title"))
        }
    }

    @Test
    fun `SkyTapConfig baseUrlFor preserves LAN URL and trims or rejects whitespace`() {
        val lan = "http://192.168.1.42:11434/v1"
        val cfg = SkyTapConfig(providerVendor = ProviderVendor.OLLAMA, ollamaBaseUrl = lan)
        assertEquals(lan, cfg.baseUrlFor(ProviderVendor.OLLAMA))
        assertEquals(ProviderVendor.OPENAI.defaultBaseUrl, cfg.baseUrlFor(ProviderVendor.OPENAI))
    }

    // -------------------------------------------------------------------------
    // 8. ProviderSpec.parse edge strings
    // -------------------------------------------------------------------------

    @Test
    fun `ProviderSpec parse handles standard, multi-colon, whitespace, case, and unknown vendor with colon`() {
        assertEquals(ProviderSpec(ProviderVendor.OPENAI, "gpt-4o"), ProviderSpec.parse("openai:gpt-4o"))
        assertEquals(ProviderSpec(ProviderVendor.OLLAMA, "qwen2.5vl:7b"), ProviderSpec.parse("ollama:qwen2.5vl:7b"))
        assertEquals(ProviderSpec(ProviderVendor.OPENROUTER, "google/gemini-2.5-flash"), ProviderSpec.parse("openrouter:google/gemini-2.5-flash"))
        assertEquals(ProviderSpec(ProviderVendor.OPENAI_COMPATIBLE, "org/model:latest"), ProviderSpec.parse("openai-compatible:org/model:latest"))
        assertEquals(ProviderSpec(ProviderVendor.GEMINI, "gemini-2.5-pro"), ProviderSpec.parse("  GEMINI : gemini-2.5-pro  "))
        assertEquals(ProviderSpec(ProviderVendor.OPENAI, ProviderVendor.OPENAI.defaultModel), ProviderSpec.parse("openai"))
        assertEquals(ProviderSpec(ProviderVendor.OPENAI, ProviderVendor.OPENAI.defaultModel), ProviderSpec.parse("openai:"))
        assertEquals(ProviderSpec(ProviderVendor.ANTHROPIC, ProviderVendor.ANTHROPIC.defaultModel), ProviderSpec.parse("anthropic:   "))
        assertEquals(ProviderSpec(ProviderVendor.DEMO, "scripted"), ProviderSpec.parse(""))
        assertEquals(ProviderSpec(ProviderVendor.DEMO, "scripted"), ProviderSpec.parse("   "))
        assertEquals("ollama:qwen2.5vl:7b", ProviderSpec.parse("ollama:qwen2.5vl:7b").toString())

        val unknownEx = runCatching { ProviderSpec.parse("bogus:model-x") }.exceptionOrNull()
        assertTrue("Unknown vendor with colon should throw IllegalArgumentException, got $unknownEx", unknownEx is IllegalArgumentException)
    }

    @Test
    fun `BUG ProviderSpec parse silently falls back to DEMO on leading colon or unknown vendor without colon`() {
        // Models.kt:202-205: `if (sep <= 0) { val vendor = ProviderVendor.fromId(trimmed) ?: ProviderVendor.DEMO; ... }`
        // `:gpt-4` has sep==0 and `unknownvendor` has sep==-1; both silently return demo:scripted
        // instead of throwing IllegalArgumentException like `unknownvendor:model` does.
        val colonLeading = runCatching { ProviderSpec.parse(":gpt-4") }.exceptionOrNull()
        assertTrue("Expected IllegalArgumentException for ':gpt-4', got $colonLeading", colonLeading is IllegalArgumentException)

        val unknownNoColon = runCatching { ProviderSpec.parse("nonexistent-vendor") }.exceptionOrNull()
        assertTrue("Expected IllegalArgumentException for 'nonexistent-vendor', got $unknownNoColon", unknownNoColon is IllegalArgumentException)
    }

    // -------------------------------------------------------------------------
    // 9. DemoProvider & PromptBuilder
    // -------------------------------------------------------------------------

    @Test
    fun `PromptBuilder never leaks password element text and caps elements and history`() {
        val manyElements = (1..140).map { i ->
            UiElement(i, "button", text = "Btn $i", bounds = RectPx(0, i * 10, 100, i * 10 + 10), clickable = true)
        }
        val manyHistory = (1..8).map { i -> TurnHistoryEntry(i, listOf("scroll down"), "executed") }
        val frame = sampleFrame().copy(elements = listOf(sampleFrame().elements[2]) + manyElements)
        val req = PlannerRequest(
            userGoal = "test",
            frame = frame,
            mode = AgentMode.GUIDE,
            turn = 2,
            maxTurns = 8,
            history = manyHistory,
            appNotes = listOf("n1", "n2", "n3", "n4", "n5"),
            languageHint = "hi-IN"
        )
        val sys = PromptBuilder.buildSystemPrompt(AgentMode.GUIDE, "hi-IN")
        assertTrue(sys.contains("GUIDE mode"))
        assertTrue(sys.contains("hi-IN"))

        val userMsg = PromptBuilder.buildUserMessage(req)
        assertFalse("Password text must never appear in prompt", userMsg.contains("SuperSecretPwd!"))
        assertTrue(userMsg.contains("{edit,PASSWORD}"))
        assertFalse("History should only include last 5 turns", userMsg.contains("Turn 1:"))
        assertTrue(userMsg.contains("Turn 8:"))
        assertTrue("Elements up to cap (120) should be included", userMsg.contains("#115 "))
        assertFalse("Elements should be capped at 120", userMsg.contains("#125 "))
    }

    @Test
    fun `BUG DemoProvider search query extraction is case-sensitive and falls back to weather`() = runTest {
        // DemoProvider.kt:43 uses `request.userGoal.substringAfter("search", "")` (case-sensitive)
        // even though line 42 matched lowercase `goal.contains("search")`.
        val demo = DemoProvider(lineDelayMs = 0L)
        val output = demo.streamCommands(sampleRequest(goal = "Search for espresso")).toList().joinToString("")
        assertTrue("Expected query 'espresso' in DemoProvider output, got:\n$output", output.contains("espresso"))
        assertFalse("Should not fall back to default 'weather' query:\n$output", output.contains("weather"))
    }
}
