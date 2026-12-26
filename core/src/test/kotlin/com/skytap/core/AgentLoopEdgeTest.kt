package com.skytap.core

import com.skytap.core.agent.ActionExecutor
import com.skytap.core.agent.AgentEvent
import com.skytap.core.agent.AgentLoop
import com.skytap.core.agent.ConfirmationHandler
import com.skytap.core.agent.ExecutionResult
import com.skytap.core.agent.RunLogSink
import com.skytap.core.agent.ScreenObserver
import com.skytap.core.commands.MobileCommand
import com.skytap.core.model.AgentMode
import com.skytap.core.model.CompanionState
import com.skytap.core.model.ProviderVendor
import com.skytap.core.model.RectPx
import com.skytap.core.model.RunStepLog
import com.skytap.core.model.ScreenFrame
import com.skytap.core.model.SkyTapConfig
import com.skytap.core.model.UiElement
import com.skytap.core.providers.ApiKeyLookup
import com.skytap.core.providers.ProviderFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AgentLoopEdgeTest {

    private fun frame(
        pkg: String = "com.example.shop",
        appLabel: String = "Shop",
        jpegBase64: String? = "U0VDUkVUX1NDUkVFTlNIT1Q=",
        isPasswordManagerForeground: Boolean = false,
        simulated: Boolean = false
    ): ScreenFrame = ScreenFrame(
        width = 1080,
        height = 2400,
        jpegBase64 = jpegBase64,
        packageName = pkg,
        appLabel = appLabel,
        isPasswordManagerForeground = isPasswordManagerForeground,
        simulated = simulated,
        elements = listOf(
            UiElement(1, "textfield", hint = "Search", bounds = RectPx(50, 100, 900, 200), clickable = true, editable = true),
            UiElement(2, "button", text = "Pay Now", bounds = RectPx(50, 300, 900, 420), clickable = true),
            UiElement(3, "button", text = "Send Message", bounds = RectPx(50, 450, 900, 560), clickable = true),
            UiElement(4, "text", text = "PRIVATE_ACCOUNT_BALANCE_99999", bounds = RectPx(50, 600, 900, 680))
        )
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

    private fun sseBody(vararg lines: String): String = buildString {
        for (line in lines) {
            val escaped = line.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
            append("""data: {"choices":[{"delta":{"content":"$escaped"}}]}""").append("\n\n")
        }
        append("data: [DONE]\n\n")
    }

    // -------------------------------------------------------------------------
    // 1. Cancellation mid-stream
    // -------------------------------------------------------------------------

    @Test
    fun `agent loop cancellation mid-stream with DemoProvider emits PAUSED and stops executing`() = runTest {
        val executed = mutableListOf<MobileCommand>()
        val events = mutableListOf<AgentEvent>()
        val firstActionStarted = CompletableDeferred<Unit>()
        val continueGate = CompletableDeferred<Unit>()

        val loop = AgentLoop(
            observer = object : ScreenObserver {
                override suspend fun captureFrame(includeImage: Boolean) = frame()
            },
            executor = object : ActionExecutor {
                override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode): ExecutionResult {
                    executed.add(command)
                    firstActionStarted.complete(Unit)
                    continueGate.await() // suspends until cancelled
                    return ExecutionResult(true, "ok")
                }
            },
            confirmHandler = object : ConfirmationHandler {
                override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long) = true
            },
            providerFactory = ProviderFactory(ApiKeyLookup { null })
        )

        var caughtCancellation = false
        val job = launch {
            try {
                loop.run(
                    "search for espresso",
                    SkyTapConfig(providerVendor = ProviderVendor.DEMO, mode = AgentMode.ASSIST)
                ) { events.add(it) }
            } catch (_: CancellationException) {
                caughtCancellation = true
            }
        }

        firstActionStarted.await()
        job.cancel()
        job.join()

        assertTrue("CancellationException should propagate out of AgentLoop.run", caughtCancellation)
        assertEquals("Only the first command before cancellation should have started", 1, executed.size)
        assertTrue(
            "Should emit PAUSED Stopped by user on cancellation, got: $events",
            events.any { it is AgentEvent.StateChanged && it.state == CompanionState.PAUSED && it.detail.contains("Stopped") }
        )
        assertFalse("Should not emit ERROR on user cancellation", events.any { it is AgentEvent.StateChanged && it.state == CompanionState.ERROR })
    }

    @Test
    fun `BUG agent loop cancellation mid-stream with OpenAiStreamProvider fails with ERROR instead of PAUSED`() = runBlocking {
        // Because OpenAiStreamProvider.kt:112 catches Exception (including CancellationException) and wraps it
        // in ProviderException, cancelling during a real HTTP stream can misreport CancellationException or
        // fail to abort a blocked OkHttp socket promptly.
        withServer { server ->
            val stream = buildString {
                append("""data: {"choices":[{"delta":{"content":"press #1\n"}}]}""").append("\n\n")
                repeat(20) { i ->
                    append("""data: {"choices":[{"delta":{"content":"scroll down 0.2\n"}}]}""").append("\n\n")
                }
                append("data: [DONE]\n\n")
            }
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(stream)
                    .throttleBody(24, 30, TimeUnit.MILLISECONDS)
            )

            val events = mutableListOf<AgentEvent>()
            val firstExecuted = CompletableDeferred<Unit>()
            val executed = mutableListOf<MobileCommand>()

            val loop = AgentLoop(
                observer = object : ScreenObserver {
                    override suspend fun captureFrame(includeImage: Boolean) = frame()
                },
                executor = object : ActionExecutor {
                    override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode): ExecutionResult {
                        executed.add(command)
                        firstExecuted.complete(Unit)
                        return ExecutionResult(true, "ok")
                    }
                },
                confirmHandler = object : ConfirmationHandler {
                    override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long) = true
                },
                providerFactory = ProviderFactory(ApiKeyLookup { null })
            )

            var caughtCancellation = false
            val job = launch {
                try {
                    loop.run(
                        "keep scrolling",
                        SkyTapConfig(
                            providerVendor = ProviderVendor.OLLAMA,
                            model = "qwen2.5vl:7b",
                            ollamaBaseUrl = server.url("/v1").toString(),
                            mode = AgentMode.ASSIST
                        )
                    ) { events.add(it) }
                } catch (_: CancellationException) {
                    caughtCancellation = true
                }
            }

            withTimeout(5_000L) {
                firstExecuted.await()
                job.cancel()
                job.join()
            }

            assertTrue("Expected CancellationException to propagate", caughtCancellation)
            assertTrue("Expected PAUSED state on cancellation, got: $events", events.any { it is AgentEvent.StateChanged && it.state == CompanionState.PAUSED })
            assertFalse("Must NOT emit Failed/ERROR on cancellation, got: $events", events.any { it is AgentEvent.Failed })
            assertTrue("Expected fewer than 5 commands executed after cancelling on first, got ${executed.size}", executed.size < 5)
        }
    }

    // -------------------------------------------------------------------------
    // 2. maxTurns enforcement (normal, below-min clamp, above-max clamp)
    // -------------------------------------------------------------------------

    @Test
    fun `agent loop enforces maxTurns and clamps out-of-range values to 1 to 20`() = runTest {
        withServer { server ->
            // Case A: maxTurns = 3 -> stops after exactly 3 turns and forwards growing history
            repeat(5) {
                server.enqueue(MockResponse().setBody(sseBody("scroll down 0.4\n")))
            }
            val events3 = mutableListOf<AgentEvent>()
            val loop3 = AgentLoop(
                observer = object : ScreenObserver {
                    override suspend fun captureFrame(includeImage: Boolean) = frame()
                },
                executor = object : ActionExecutor {
                    override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode) =
                        ExecutionResult(true, "ok", dryRunSimulated = true)
                },
                confirmHandler = object : ConfirmationHandler {
                    override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long) = true
                },
                providerFactory = ProviderFactory(ApiKeyLookup { null })
            )

            val steps3 = loop3.run(
                "browse feed continuously",
                SkyTapConfig(
                    providerVendor = ProviderVendor.OLLAMA,
                    ollamaBaseUrl = server.url("/v1").toString(),
                    mode = AgentMode.DRY_RUN,
                    maxTurns = 3,
                    runUntilDone = false
                )
            ) { events3.add(it) }

            assertEquals("Should make exactly 3 LLM turns", 3, server.requestCount)
            assertEquals(3, steps3.size)
            assertEquals(listOf(1, 2, 3), steps3.map { it.turn })
            assertTrue(events3.any { it is AgentEvent.Completed && it.summary.contains("Reached turn limit (3 turns)") })

            // Verify turn 2 & turn 3 requests include prior history
            val r1 = server.takeRequest().body.readUtf8()
            val r2 = server.takeRequest().body.readUtf8()
            val r3 = server.takeRequest().body.readUtf8()
            assertTrue(r1.contains("Turn: 1/3"))
            assertTrue(r2.contains("Turn: 2/3") && r2.contains("Previous turns:"))
            assertTrue(r3.contains("Turn: 3/3") && r3.contains("Turn 2:"))
        }

        // Case B: maxTurns = 0 (and -5) clamped to 1
        withServer { server ->
            repeat(3) { server.enqueue(MockResponse().setBody(sseBody("scroll down 0.4\n"))) }
            val loop = AgentLoop(
                observer = object : ScreenObserver {
                    override suspend fun captureFrame(includeImage: Boolean) = frame()
                },
                executor = object : ActionExecutor {
                    override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode) =
                        ExecutionResult(true, "ok", dryRunSimulated = true)
                },
                confirmHandler = object : ConfirmationHandler {
                    override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long) = true
                },
                providerFactory = ProviderFactory(ApiKeyLookup { null })
            )
            loop.run(
                "keep going",
                SkyTapConfig(
                    providerVendor = ProviderVendor.OLLAMA,
                    ollamaBaseUrl = server.url("/v1").toString(),
                    mode = AgentMode.DRY_RUN,
                    maxTurns = 0,
                    runUntilDone = false
                )
            )
            assertEquals("maxTurns=0 should clamp to 1", 1, server.requestCount)
        }

        // Case C: maxTurns = 30 clamped to 20
        withServer { server ->
            repeat(25) { server.enqueue(MockResponse().setBody(sseBody("scroll down 0.4\n"))) }
            val events20 = mutableListOf<AgentEvent>()
            val loop = AgentLoop(
                observer = object : ScreenObserver {
                    override suspend fun captureFrame(includeImage: Boolean) = frame()
                },
                executor = object : ActionExecutor {
                    override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode) =
                        ExecutionResult(true, "ok", dryRunSimulated = true)
                },
                confirmHandler = object : ConfirmationHandler {
                    override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long) = true
                },
                providerFactory = ProviderFactory(ApiKeyLookup { null })
            )
            loop.run(
                "keep going forever",
                SkyTapConfig(
                    providerVendor = ProviderVendor.OLLAMA,
                    ollamaBaseUrl = server.url("/v1").toString(),
                    mode = AgentMode.DRY_RUN,
                    maxTurns = 30,
                    runUntilDone = false
                )
            ) { events20.add(it) }
            assertEquals("maxTurns=30 should clamp to 20", 20, server.requestCount)
            assertTrue(events20.any { it is AgentEvent.Completed && it.summary.contains("Reached turn limit (20 turns)") })
        }
    }

    // -------------------------------------------------------------------------
    // 3. Private mode & Password manager blackout (no screenshots/text sent)
    // -------------------------------------------------------------------------

    @Test
    fun `private mode blocks wrong foreground app before any screenshot or text is sent to provider`() = runTest {
        withServer { server ->
            server.enqueue(MockResponse().setBody(sseBody("done \"should never run\"\n")))
            val events = mutableListOf<AgentEvent>()
            val executed = mutableListOf<MobileCommand>()

            val loop = AgentLoop(
                observer = object : ScreenObserver {
                    override suspend fun captureFrame(includeImage: Boolean) = frame(
                        pkg = "com.bank.secret",
                        appLabel = "Secret Bank",
                        jpegBase64 = "SECRET_BANK_SCREENSHOT_DATA"
                    )
                },
                executor = object : ActionExecutor {
                    override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode): ExecutionResult {
                        executed.add(command)
                        return ExecutionResult(true, "ok")
                    }
                },
                confirmHandler = object : ConfirmationHandler {
                    override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long) = true
                },
                providerFactory = ProviderFactory(ApiKeyLookup { null })
            )

            loop.run(
                "find my statement",
                SkyTapConfig(
                    providerVendor = ProviderVendor.OLLAMA,
                    ollamaBaseUrl = server.url("/v1").toString(),
                    mode = AgentMode.ASSIST,
                    privateAppPackage = "com.allowed.app"
                )
            ) { events.add(it) }

            assertEquals("ZERO HTTP requests (no screenshot or text) may be sent in Private Mode violation", 0, server.requestCount)
            assertTrue(executed.isEmpty())
            assertTrue(events.any { it is AgentEvent.Failed && it.reason.contains("Private Mode") })
        }
    }

    @Test
    fun `private mode stops on turn 2 when foreground app switches away from allowed package`() = runTest {
        withServer { server ->
            server.enqueue(MockResponse().setBody(sseBody("press #1\n")))
            server.enqueue(MockResponse().setBody(sseBody("done \"leaked\"\n")))

            val turnCounter = AtomicInteger(0)
            val events = mutableListOf<AgentEvent>()
            val loop = AgentLoop(
                observer = object : ScreenObserver {
                    override suspend fun captureFrame(includeImage: Boolean): ScreenFrame {
                        return if (turnCounter.incrementAndGet() == 1) {
                            frame(pkg = "COM.ALLOWED.APP", jpegBase64 = "ALLOWED_SHOT")
                        } else {
                            frame(pkg = "com.private.messages", jpegBase64 = "SENSITIVE_CHAT_SHOT")
                        }
                    }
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

            loop.run(
                "do multi step task",
                SkyTapConfig(
                    providerVendor = ProviderVendor.OLLAMA,
                    ollamaBaseUrl = server.url("/v1").toString(),
                    mode = AgentMode.ASSIST,
                    privateAppPackage = "com.allowed.app"
                )
            ) { events.add(it) }

            assertEquals("Only turn 1 (allowed app) may contact provider; turn 2 must be blocked", 1, server.requestCount)
            val reqBody = server.takeRequest().body.readUtf8()
            assertFalse("Turn 2 screenshot must never be sent", reqBody.contains("SENSITIVE_CHAT_SHOT"))
            assertTrue(events.any { it is AgentEvent.Failed && it.reason.contains("Private Mode") })
        }
    }

    @Test
    fun `password manager blackout prevents sending screenshots or UI text to remote provider`() = runTest {
        withServer { server ->
            server.enqueue(MockResponse().setBody(sseBody("done \"leaked\"\n")))
            val events = mutableListOf<AgentEvent>()
            val loop = AgentLoop(
                observer = object : ScreenObserver {
                    override suspend fun captureFrame(includeImage: Boolean) = frame(
                        pkg = "com.agilebits.onepassword",
                        appLabel = "1Password",
                        jpegBase64 = "VAULT_SCREENSHOT",
                        isPasswordManagerForeground = true
                    )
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

            loop.run(
                "find my login",
                SkyTapConfig(
                    providerVendor = ProviderVendor.OLLAMA,
                    ollamaBaseUrl = server.url("/v1").toString(),
                    mode = AgentMode.ASSIST,
                    hidePasswordManagers = true
                )
            ) { events.add(it) }

            assertEquals("Password manager frame must NEVER reach the provider", 0, server.requestCount)
            assertTrue(events.any { it is AgentEvent.Failed && it.reason.contains("password manager", ignoreCase = true) })
        }
    }

    @Test
    fun `BUG private mode fails open when foreground packageName is blank and leaks screenshot and UI text`() = runTest {
        // AgentLoop.kt:295-298 requires `frame.packageName.isNotBlank()` before blocking in Private Mode.
        // When Android returns an empty/null packageName (system overlay, notification shade, lock screen,
        // window transition), Private Mode fails OPEN and transmits screenshot + UI text to the remote LLM!
        withServer { server ->
            server.enqueue(MockResponse().setBody(sseBody("done \"leaked\"\n")))
            val events = mutableListOf<AgentEvent>()
            val loop = AgentLoop(
                observer = object : ScreenObserver {
                    override suspend fun captureFrame(includeImage: Boolean) = frame(
                        pkg = "",
                        appLabel = "",
                        jpegBase64 = "SENSITIVE_NOTIFICATION_SHADE_SCREENSHOT"
                    )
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

            loop.run(
                "read the screen",
                SkyTapConfig(
                    providerVendor = ProviderVendor.OLLAMA,
                    ollamaBaseUrl = server.url("/v1").toString(),
                    mode = AgentMode.ASSIST,
                    privateAppPackage = "com.allowed.app"
                )
            ) { events.add(it) }

            assertEquals("Private Mode must fail CLOSED when packageName is blank (0 requests sent)", 0, server.requestCount)
            assertTrue("Expected Private Mode failure event", events.any { it is AgentEvent.Failed && it.reason.contains("Private Mode") })
        }
    }

    // -------------------------------------------------------------------------
    // 4. Touch mode opt-in required
    // -------------------------------------------------------------------------

    @Test
    fun `touch mode requires explicit touchModeAllowed opt-in for both instant and planner flows`() = runTest {
        var observerCalled = false
        val executed = mutableListOf<Pair<MobileCommand, AgentMode>>()

        val loop = AgentLoop(
            observer = object : ScreenObserver {
                override suspend fun captureFrame(includeImage: Boolean): ScreenFrame {
                    observerCalled = true
                    return frame()
                }
            },
            executor = object : ActionExecutor {
                override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode): ExecutionResult {
                    executed.add(command to mode)
                    return ExecutionResult(true, "ok")
                }
            },
            confirmHandler = object : ConfirmationHandler {
                override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long) = true
            },
            providerFactory = ProviderFactory(ApiKeyLookup { null })
        )

        // Blocked without opt-in (planner command)
        val eventsDenied = mutableListOf<AgentEvent>()
        val stepsDenied = loop.run(
            "search for coffee",
            SkyTapConfig(providerVendor = ProviderVendor.DEMO, mode = AgentMode.TOUCH, touchModeAllowed = false)
        ) { eventsDenied.add(it) }
        assertTrue(stepsDenied.isEmpty())
        assertFalse("Observer should not even be invoked when Touch mode is disabled", observerCalled)
        assertTrue(executed.isEmpty())
        assertTrue(eventsDenied.any { it is AgentEvent.Failed && it.reason.contains("Touch mode is disabled") })

        // Allowed when explicitly opted in
        val eventsAllowed = mutableListOf<AgentEvent>()
        val stepsAllowed = loop.run(
            "scroll down",
            SkyTapConfig(providerVendor = ProviderVendor.DEMO, mode = AgentMode.TOUCH, touchModeAllowed = true)
        ) { eventsAllowed.add(it) }
        assertTrue(observerCalled)
        assertEquals(1, executed.size)
        assertEquals(AgentMode.TOUCH, executed.single().second)
        assertEquals(1, stepsAllowed.size)
        assertTrue(eventsAllowed.any { it is AgentEvent.Completed })
    }

    // -------------------------------------------------------------------------
    // 5. Confirmation timeout & deny paths
    // -------------------------------------------------------------------------

    @Test
    fun `confirmation timeout (30s) defaults to deny and prevents execution of risky and subsequent commands`() = runTest {
        withServer { server ->
            server.enqueue(MockResponse().setBody(sseBody("press #2\npress #1\ndone \"paid\"\n")))
            val executed = mutableListOf<MobileCommand>()
            val events = mutableListOf<AgentEvent>()

            val loop = AgentLoop(
                observer = object : ScreenObserver {
                    override suspend fun captureFrame(includeImage: Boolean) = frame()
                },
                executor = object : ActionExecutor {
                    override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode): ExecutionResult {
                        executed.add(command)
                        return ExecutionResult(true, "ok")
                    }
                },
                confirmHandler = object : ConfirmationHandler {
                    override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long): Boolean {
                        awaitCancellation() // never answers -> triggers withTimeoutOrNull(30_000L) in virtual time
                    }
                },
                providerFactory = ProviderFactory(ApiKeyLookup { null })
            )

            val steps = loop.run(
                "complete checkout",
                SkyTapConfig(
                    providerVendor = ProviderVendor.OLLAMA,
                    ollamaBaseUrl = server.url("/v1").toString(),
                    mode = AgentMode.ASSIST,
                    confirmationsEnabled = false // Pay Now is alwaysAsk=true!
                )
            ) { events.add(it) }

            assertTrue("Timed-out confirmation must NEVER execute risky or subsequent commands", executed.isEmpty())
            assertEquals("Only the cancelled step should be recorded (not press #1 or done)", 1, steps.size)
            assertEquals("cancelled", steps.single().verdict)
            assertFalse(steps.single().executed)
            assertTrue(steps.single().message.contains("timed out", ignoreCase = true))
            assertTrue(events.any { it is AgentEvent.StateChanged && it.state == CompanionState.CONFIRMING })
            assertTrue(events.any { it is AgentEvent.StateChanged && it.state == CompanionState.PAUSED })
            assertTrue(events.any { it is AgentEvent.Failed })
        }
    }

    @Test
    fun `confirmation approval executes risky command and records confirmed verdict`() = runTest {
        withServer { server ->
            server.enqueue(MockResponse().setBody(sseBody("press #3\ndone \"sent\"\n")))
            val executed = mutableListOf<MobileCommand>()
            val events = mutableListOf<AgentEvent>()
            var askedAlways = true

            val loop = AgentLoop(
                observer = object : ScreenObserver {
                    override suspend fun captureFrame(includeImage: Boolean) = frame()
                },
                executor = object : ActionExecutor {
                    override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode): ExecutionResult {
                        executed.add(command)
                        return ExecutionResult(true, "sent ok")
                    }
                },
                confirmHandler = object : ConfirmationHandler {
                    override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long): Boolean {
                        askedAlways = alwaysAsk
                        return true
                    }
                },
                providerFactory = ProviderFactory(ApiKeyLookup { null })
            )

            val steps = loop.run(
                "send it",
                SkyTapConfig(
                    providerVendor = ProviderVendor.OLLAMA,
                    ollamaBaseUrl = server.url("/v1").toString(),
                    mode = AgentMode.ASSIST,
                    confirmationsEnabled = true
                )
            ) { events.add(it) }

            assertFalse("Send Message is standard confirm (alwaysAsk=false)", askedAlways)
            assertEquals(1, executed.size)
            assertEquals("confirmed", steps.first().verdict)
            assertTrue(steps.first().executed)
            assertTrue(events.any { it is AgentEvent.Completed && it.summary == "sent" })
        }
    }

    @Test
    fun `BUG instant command declined or timed-out confirmation still emits Completed instead of Failed`() = runTest {
        // AgentLoop.kt:143 only checks `step.verdict.startsWith("denied")` and forgets `step.verdict == "cancelled"`,
        // unlike planner path line 225. So declining `type 4111111111111111` (instant command triggering card
        // always-ask confirmation) emits DONE + Completed (and line 149 even leaks the raw goal in summary!).
        val executed = mutableListOf<MobileCommand>()
        val events = mutableListOf<AgentEvent>()
        val loop = AgentLoop(
            observer = object : ScreenObserver {
                override suspend fun captureFrame(includeImage: Boolean) = frame()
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

        val steps = loop.run(
            "type 4111111111111111",
            SkyTapConfig(mode = AgentMode.ASSIST, confirmationsEnabled = true)
        ) { events.add(it) }

        assertTrue("Declined card-type instant command must not execute", executed.isEmpty())
        assertEquals(1, steps.size)
        assertEquals("cancelled", steps.single().verdict)
        assertFalse(steps.single().executed)
        assertTrue("Declined instant command should emit Failed, got: $events", events.any { it is AgentEvent.Failed })
        assertFalse("Declined instant command must NOT emit Completed, got: $events", events.any { it is AgentEvent.Completed })
        assertFalse(
            "Instant command completion/state events must never leak typed card number, got: $events",
            events.any { it.toString().contains("4111111111111111") }
        )
    }

    @Test
    fun `BUG instant type command leaks raw plaintext typed text in Completed and DONE event summary`() = runTest {
        // AgentLoop.kt:149 builds `summary = "Ran instant command: $trimmedGoal"` using the raw unredacted goal,
        // leaking typed text/credentials into CompanionState.DONE and AgentEvent.Completed even though
        // RunStepLog.redactedCommand properly redacted it to `[typed N chars: ...]`.
        val events = mutableListOf<AgentEvent>()
        val loop = AgentLoop(
            observer = object : ScreenObserver {
                override suspend fun captureFrame(includeImage: Boolean) = frame()
            },
            executor = object : ActionExecutor {
                override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode) =
                    ExecutionResult(true, "typed")
            },
            confirmHandler = object : ConfirmationHandler {
                override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long) = true
            },
            providerFactory = ProviderFactory(ApiKeyLookup { null })
        )

        val steps = loop.run(
            "type 4111111111111111",
            SkyTapConfig(mode = AgentMode.ASSIST, confirmationsEnabled = true)
        ) { events.add(it) }

        assertFalse("Step log redacts typed card", steps.single().redactedCommand.contains("4111111111111111"))
        val completed = events.filterIsInstance<AgentEvent.Completed>().single()
        assertFalse(
            "AgentEvent.Completed summary leaked raw typed card number: ${completed.summary}",
            completed.summary.contains("4111111111111111")
        )
    }

    // -------------------------------------------------------------------------
    // 6. DRY_RUN & GUIDE mode safety invariants
    // -------------------------------------------------------------------------

    @Test
    fun `DRY_RUN never invokes confirmation handler and never passes live mode to executor`() = runTest {
        val observedModes = mutableListOf<AgentMode>()
        var confirmCalls = 0
        val loop = AgentLoop(
            observer = object : ScreenObserver {
                override suspend fun captureFrame(includeImage: Boolean) = frame()
            },
            executor = object : ActionExecutor {
                override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode): ExecutionResult {
                    observedModes.add(mode)
                    return ExecutionResult(true, "dry-run simulated", dryRunSimulated = true)
                }
            },
            confirmHandler = object : ConfirmationHandler {
                override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long): Boolean {
                    confirmCalls++
                    return false
                }
            },
            providerFactory = ProviderFactory(ApiKeyLookup { null })
        )

        val steps = loop.run(
            "pay now",
            SkyTapConfig(providerVendor = ProviderVendor.DEMO, mode = AgentMode.DRY_RUN)
        )
        assertEquals("DRY_RUN must not prompt user for confirmation", 0, confirmCalls)
        assertTrue("Executor must only ever receive AgentMode.DRY_RUN, got: $observedModes", observedModes.all { it == AgentMode.DRY_RUN })
        val payStep = steps.first { it.redactedCommand.startsWith("press #2") }
        assertEquals("would-ask (always)", payStep.verdict)
    }

    @Test
    fun `BUG DRY_RUN marks simulated mutating steps as executed=true ignoring ExecutionResult dryRunSimulated`() = runTest {
        // AgentLoop.kt:348 and :426 assign `executed = res.ok` and never inspect `res.dryRunSimulated` or `mode == AgentMode.DRY_RUN`.
        // As a result, RunStepLog.executed is true for DRY_RUN simulated mutating actions (even payment buttons!).
        val loop = AgentLoop(
            observer = object : ScreenObserver {
                override suspend fun captureFrame(includeImage: Boolean) = frame()
            },
            executor = object : ActionExecutor {
                override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode): ExecutionResult {
                    return ExecutionResult(ok = true, message = "simulated", dryRunSimulated = true)
                }
            },
            confirmHandler = object : ConfirmationHandler {
                override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long) = false
            },
            providerFactory = ProviderFactory(ApiKeyLookup { null })
        )

        val steps = loop.run(
            "pay now",
            SkyTapConfig(providerVendor = ProviderVendor.DEMO, mode = AgentMode.DRY_RUN)
        )
        val payStep = steps.first { it.redactedCommand.startsWith("press #2") }
        assertEquals("would-ask (always)", payStep.verdict)
        assertFalse(
            "DRY_RUN simulated step should report executed=false, but got executed=${payStep.executed} (verdict=${payStep.verdict})",
            payStep.executed
        )
    }

    @Test
    fun `GUIDE mode denies mutating commands from provider and never executes them`() = runTest {
        withServer { server ->
            server.enqueue(MockResponse().setBody(sseBody("tap 500 500\ndone \"tapped\"\n")))
            val executed = mutableListOf<MobileCommand>()
            val events = mutableListOf<AgentEvent>()

            val loop = AgentLoop(
                observer = object : ScreenObserver {
                    override suspend fun captureFrame(includeImage: Boolean) = frame()
                },
                executor = object : ActionExecutor {
                    override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode): ExecutionResult {
                        executed.add(command)
                        return ExecutionResult(true, "ok")
                    }
                },
                confirmHandler = object : ConfirmationHandler {
                    override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long) = true
                },
                providerFactory = ProviderFactory(ApiKeyLookup { null })
            )

            val steps = loop.run(
                "scroll down", // Even instant command phrasing must NOT run as instant in GUIDE mode
                SkyTapConfig(
                    providerVendor = ProviderVendor.OLLAMA,
                    ollamaBaseUrl = server.url("/v1").toString(),
                    mode = AgentMode.GUIDE
                )
            ) { events.add(it) }

            assertTrue("GUIDE mode must never execute mutating commands", executed.isEmpty())
            assertEquals("denied", steps.single().verdict)
            assertFalse(steps.single().executed)
            assertTrue(events.any { it is AgentEvent.Failed && it.reason.contains("Guide mode") })
        }
    }

    // -------------------------------------------------------------------------
    // 7. Provider & infrastructure exceptions surface cleanly without crashing
    // -------------------------------------------------------------------------

    @Test
    fun `missing API key, HTTP 401 with key in body, timeout, and mid-stream error all surface cleanly without throwing`() = runTest {
        // 7a. Missing API key in ProviderFactory
        val eventsMissing = mutableListOf<AgentEvent>()
        val loopMissing = AgentLoop(
            observer = object : ScreenObserver {
                override suspend fun captureFrame(includeImage: Boolean) = frame()
            },
            executor = object : ActionExecutor {
                override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode) = ExecutionResult(true, "ok")
            },
            confirmHandler = object : ConfirmationHandler {
                override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long) = true
            },
            providerFactory = ProviderFactory(ApiKeyLookup { null })
        )
        val stepsMissing = loopMissing.run(
            "find settings",
            SkyTapConfig(providerVendor = ProviderVendor.OPENAI, mode = AgentMode.ASSIST)
        ) { eventsMissing.add(it) }
        assertTrue(stepsMissing.isEmpty())
        assertTrue(eventsMissing.any { it is AgentEvent.StateChanged && it.state == CompanionState.ERROR })
        assertTrue(eventsMissing.any { it is AgentEvent.Failed && it.reason.contains("No API key saved") })

        // 7b. HTTP 401 containing secret key + slow timeout + mid-stream error preserving prior step
        withServer { server ->
            val secretKey = "sk-agentloop-secret-key-1234567890"
            val shortClient = OkHttpClient.Builder()
                .readTimeout(150, TimeUnit.MILLISECONDS)
                .build()
            val factory = ProviderFactory(ApiKeyLookup { secretKey }, shortClient)
            val sinkSteps = mutableListOf<RunStepLog>()
            val loop = AgentLoop(
                observer = object : ScreenObserver {
                    override suspend fun captureFrame(includeImage: Boolean) = frame()
                },
                executor = object : ActionExecutor {
                    override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode) = ExecutionResult(true, "ok")
                },
                confirmHandler = object : ConfirmationHandler {
                    override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long) = true
                },
                providerFactory = factory,
                logSink = object : RunLogSink {
                    override fun append(step: RunStepLog) { sinkSteps.add(step) }
                }
            )
            val cfg = SkyTapConfig(
                providerVendor = ProviderVendor.OPENAI_COMPATIBLE,
                customBaseUrl = server.url("/v1").toString(),
                mode = AgentMode.ASSIST
            )

            // HTTP 401 echoing secret key -> scrubbed in Failed event
            server.enqueue(MockResponse().setResponseCode(401).setBody("Bad token: $secretKey"))
            val events401 = mutableListOf<AgentEvent>()
            loop.run("find settings", cfg) { events401.add(it) }
            val failed401 = events401.filterIsInstance<AgentEvent.Failed>().single()
            assertTrue(failed401.reason.contains("HTTP 401"))
            assertFalse("API key must never surface in AgentEvent.Failed", failed401.reason.contains(secretKey))
            assertTrue(failed401.reason.contains("[REDACTED_KEY]"))

            // Slow server timeout -> Failed cleanly
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val eventsTimeout = mutableListOf<AgentEvent>()
            loop.run("find settings", cfg) { eventsTimeout.add(it) }
            assertTrue(eventsTimeout.any { it is AgentEvent.StateChanged && it.state == CompanionState.ERROR })
            assertTrue(eventsTimeout.any { it is AgentEvent.Failed })

            // Mid-stream disconnect after 1 valid command -> step 1 preserved + Failed emitted
            server.enqueue(
                MockResponse()
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody("""data: {"choices":[{"delta":{"content":"press #1\n"}}]}""" + "\n\n")
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            )
            val eventsMid = mutableListOf<AgentEvent>()
            val stepsMid = loop.run("find settings", cfg) { eventsMid.add(it) }
            // Regardless of whether OkHttp saw EOF cleanly or raised IOException, loop must not crash
            assertTrue("Loop must terminate with either Completed or Failed", eventsMid.any { it is AgentEvent.Completed || it is AgentEvent.Failed })
            assertTrue("Sink should match recorded steps", sinkSteps.size >= stepsMid.size)
        }
    }

    @Test
    fun `empty goal, observer exception, confirmHandler exception, and prose-only model output are handled cleanly`() = runTest {
        // Empty goal
        val emptyEvents = mutableListOf<AgentEvent>()
        val emptyLoop = AgentLoop(
            observer = object : ScreenObserver {
                override suspend fun captureFrame(includeImage: Boolean) = error("should not be called")
            },
            executor = object : ActionExecutor {
                override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode) = ExecutionResult(true, "ok")
            },
            confirmHandler = object : ConfirmationHandler {
                override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long) = true
            },
            providerFactory = ProviderFactory(ApiKeyLookup { null })
        )
        assertTrue(emptyLoop.run("   ", SkyTapConfig()) { emptyEvents.add(it) }.isEmpty())
        assertTrue(emptyEvents.any { it is AgentEvent.Failed && it.reason == "Empty command" })

        // Observer throws
        val obsEvents = mutableListOf<AgentEvent>()
        emptyLoop.run("scroll down", SkyTapConfig(mode = AgentMode.ASSIST)) { obsEvents.add(it) }
        assertTrue(obsEvents.any { it is AgentEvent.StateChanged && it.state == CompanionState.ERROR })
        assertTrue(obsEvents.any { it is AgentEvent.Failed && it.reason.contains("should not be called") })

        // Prose-only response completes gracefully without crashing
        withServer { server ->
            server.enqueue(MockResponse().setBody(sseBody("I cannot find that button on screen.\n")))
            val proseEvents = mutableListOf<AgentEvent>()
            val proseLoop = AgentLoop(
                observer = object : ScreenObserver {
                    override suspend fun captureFrame(includeImage: Boolean) = frame()
                },
                executor = object : ActionExecutor {
                    override suspend fun execute(command: MobileCommand, frame: ScreenFrame, mode: AgentMode) = ExecutionResult(true, "ok")
                },
                confirmHandler = object : ConfirmationHandler {
                    override suspend fun requestConfirmation(summary: String, reason: String, alwaysAsk: Boolean, timeoutMs: Long) = true
                },
                providerFactory = ProviderFactory(ApiKeyLookup { null })
            )
            val steps = proseLoop.run(
                "find unicorn",
                SkyTapConfig(providerVendor = ProviderVendor.OLLAMA, ollamaBaseUrl = server.url("/v1").toString(), mode = AgentMode.ASSIST)
            ) { proseEvents.add(it) }
            assertTrue(steps.isEmpty())
            assertTrue(proseEvents.any { it is AgentEvent.Completed && it.summary.contains("cannot find that button") })
        }
    }
}
