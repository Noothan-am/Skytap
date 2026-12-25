package com.skytap.core

import com.skytap.core.agent.ActionExecutor
import com.skytap.core.agent.AgentEvent
import com.skytap.core.agent.AgentLoop
import com.skytap.core.agent.ConfirmationHandler
import com.skytap.core.agent.ExecutionResult
import com.skytap.core.agent.ScreenObserver
import com.skytap.core.commands.MobileCommand
import com.skytap.core.model.AgentMode
import com.skytap.core.model.ProviderVendor
import com.skytap.core.model.RectPx
import com.skytap.core.model.ScreenFrame
import com.skytap.core.model.SkyTapConfig
import com.skytap.core.model.UiElement
import com.skytap.core.providers.AnthropicStreamProvider
import com.skytap.core.providers.ApiKeyLookup
import com.skytap.core.providers.GeminiStreamProvider
import com.skytap.core.providers.OpenAiStreamProvider
import com.skytap.core.providers.PlannerRequest
import com.skytap.core.providers.ProviderFactory
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProvidersAndAgentLoopTest {

    private fun testFrame(pkg: String = "com.example.app"): ScreenFrame = ScreenFrame(
        width = 1080,
        height = 2400,
        packageName = pkg,
        appLabel = "Demo",
        elements = listOf(
            UiElement(1, "textfield", hint = "Search", bounds = RectPx(50, 100, 900, 200), clickable = true, editable = true),
            UiElement(2, "button", text = "Pay Now", bounds = RectPx(50, 300, 900, 420), clickable = true)
        )
    )

    @Test
    fun `openai stream provider parses SSE deltas offline`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    """
                    data: {"choices":[{"delta":{"content":"say \"Hi\"\n"}}]}

                    data: {"choices":[{"delta":{"content":"scroll down 0.5\ndone \"OK\"\n"}}]}

                    data: [DONE]

                    """.trimIndent()
                )
        )
        server.start()
        try {
            val provider = OpenAiStreamProvider(
                vendorId = "openai",
                model = "gpt-4.1-mini",
                baseUrl = server.url("/v1").toString(),
                apiKey = "sk-test-secret",
                client = OkHttpClient()
            )
            val chunks = provider.streamCommands(
                PlannerRequest("scroll", testFrame(), AgentMode.DRY_RUN, 1, 4)
            ).toList()
            val full = chunks.joinToString("")
            assertTrue(full.contains("scroll down 0.5"))
            assertTrue(full.contains("done \"OK\""))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `gemini stream provider parses SSE parts offline`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    """
                    data: {"candidates":[{"content":{"parts":[{"text":"press #1\n"}]}}]}

                    data: {"candidates":[{"content":{"parts":[{"text":"done \"Tapped\"\n"}]}}]}

                    """.trimIndent()
                )
        )
        server.start()
        try {
            val provider = GeminiStreamProvider(
                model = "gemini-2.5-flash",
                baseUrl = server.url("/v1beta").toString(),
                apiKey = "AIzaTestKey1234567890",
                client = OkHttpClient()
            )
            val full = provider.streamCommands(
                PlannerRequest("tap search", testFrame(), AgentMode.ASSIST, 1, 4)
            ).toList().joinToString("")
            assertTrue(full.contains("press #1"))
            assertTrue(full.contains("done \"Tapped\""))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `anthropic stream provider parses content_block_delta SSE offline`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(
                    """
                    data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"back\n"}}

                    data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"done \"Went back\"\n"}}

                    """.trimIndent()
                )
        )
        server.start()
        try {
            val provider = AnthropicStreamProvider(
                model = "claude-sonnet-4-20250514",
                baseUrl = server.url("/v1").toString(),
                apiKey = "sk-ant-test-key",
                client = OkHttpClient()
            )
            val full = provider.streamCommands(
                PlannerRequest("go back", testFrame(), AgentMode.ASSIST, 1, 4)
            ).toList().joinToString("")
            assertTrue(full.contains("back"))
            assertTrue(full.contains("done \"Went back\""))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `agent loop blocks password manager foreground and respects declined payment confirmation`() = runTest {
        val executed = mutableListOf<MobileCommand>()
        val events = mutableListOf<AgentEvent>()

        val loopWithVault = AgentLoop(
            observer = object : ScreenObserver {
                override suspend fun captureFrame(includeImage: Boolean) = testFrame("com.x8bit.bitwarden")
            },
            executor = object : ActionExecutor {
                override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode): ExecutionResult {
                    executed.add(command)
                    return ExecutionResult(true, "ok")
                }
            },
            confirmHandler = object : ConfirmationHandler {
                override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long) = false
            },
            providerFactory = ProviderFactory(ApiKeyLookup { null })
        )

        loopWithVault.run("scroll down", SkyTapConfig(mode = AgentMode.ASSIST, hidePasswordManagers = true)) {
            events.add(it)
        }
        assertTrue(executed.isEmpty())
        assertTrue(events.any { it is AgentEvent.Failed && it.reason.contains("password manager", ignoreCase = true) })

        // Now test payment confirmation declined in Assist mode -> Pay Now must NOT execute
        val payEvents = mutableListOf<AgentEvent>()
        val loopPay = AgentLoop(
            observer = object : ScreenObserver {
                override suspend fun captureFrame(includeImage: Boolean) = testFrame("com.example.shop")
            },
            executor = object : ActionExecutor {
                override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode): ExecutionResult {
                    executed.add(command)
                    return ExecutionResult(true, "ok")
                }
            },
            confirmHandler = object : ConfirmationHandler {
                override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long) = false
            },
            providerFactory = ProviderFactory(ApiKeyLookup { null })
        )
        val steps = loopPay.run(
            "pay now",
            SkyTapConfig(providerVendor = ProviderVendor.DEMO, mode = AgentMode.ASSIST, confirmationsEnabled = false)
        ) { payEvents.add(it) }

        assertTrue(executed.isEmpty())
        assertTrue(steps.any { it.verdict == "cancelled" && !it.executed })
        assertTrue(payEvents.any { it is AgentEvent.Failed })
    }

    @Test
    fun `agent loop rejects touch mode unless explicitly opted in`() = runTest {
        val events = mutableListOf<AgentEvent>()
        val loop = AgentLoop(
            observer = object : ScreenObserver {
                override suspend fun captureFrame(includeImage: Boolean) = testFrame()
            },
            executor = object : ActionExecutor {
                override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode) =
                    ExecutionResult(true, "ok")
            },
            confirmHandler = object : ConfirmationHandler {
                override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long) = true
            },
            providerFactory = ProviderFactory(ApiKeyLookup { null })
        )

        val steps = loop.run("scroll down", SkyTapConfig(mode = AgentMode.TOUCH, touchModeAllowed = false)) {
            events.add(it)
        }
        assertTrue(steps.isEmpty())
        assertTrue(events.any { it is AgentEvent.Failed && it.reason.contains("Touch mode is disabled") })
    }

    @Test
    fun `agent loop runs offline demo search end-to-end and redacts typed text in step log`() = runTest {
        val steps = AgentLoop(
            observer = object : ScreenObserver {
                override suspend fun captureFrame(includeImage: Boolean) = testFrame()
            },
            executor = object : ActionExecutor {
                override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode) =
                    ExecutionResult(true, "simulated", dryRunSimulated = true)
            },
            confirmHandler = object : ConfirmationHandler {
                override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long) = true
            },
            providerFactory = ProviderFactory(ApiKeyLookup { null })
        ).run(
            "search for espresso",
            SkyTapConfig(providerVendor = ProviderVendor.DEMO, mode = AgentMode.DRY_RUN)
        )

        assertTrue(steps.isNotEmpty())
        val typeStep = steps.first { it.redactedCommand.startsWith("type #1") }
        assertFalse(typeStep.redactedCommand.contains("espresso"))
        assertTrue(typeStep.redactedCommand.contains("[typed 8 chars: text]"))
    }
}
