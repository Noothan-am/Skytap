package com.skytap.mobile

import android.provider.Settings
import android.view.accessibility.AccessibilityWindowInfo
import com.skytap.core.model.ActionTiming
import com.skytap.core.model.AgentMode
import com.skytap.core.model.CompanionState
import com.skytap.core.model.ProviderVendor
import com.skytap.core.model.RectPx
import com.skytap.core.model.RunStepLog
import com.skytap.core.model.UiElement
import com.skytap.mobile.controller.PendingConfirmation
import com.skytap.mobile.controller.ReadinessStatus
import com.skytap.mobile.controller.SkyTapController
import com.skytap.mobile.controller.SkyTapUiState
import com.skytap.mobile.data.LocalRunHistoryStore
import com.skytap.mobile.overlay.FloatingCompanionService
import com.skytap.mobile.overlay.OverlayAnnotation
import com.skytap.mobile.service.ScreenCaptureService
import com.skytap.mobile.service.SkyTapAccessibilityService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AppLayerUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun pendingConfirmation_resolvesApproveAndFirstResolutionWins() = runTest {
        val deferred = CompletableDeferred<Boolean>()
        val pending = PendingConfirmation(
            summary = "Tap Pay Now",
            reason = "Payment control",
            alwaysAsk = true,
            timeoutMs = 30_000L,
            deferred = deferred
        )

        pending.resolve(true)
        pending.resolve(false) // second resolution must be ignored

        assertTrue(deferred.await())
    }

    @Test
    fun pendingConfirmation_resolvesDeclineAndIgnoresSubsequentApprove() = runTest {
        val deferred = CompletableDeferred<Boolean>()
        val pending = PendingConfirmation(
            summary = "Delete item",
            reason = "Irreversible action",
            alwaysAsk = false,
            timeoutMs = 30_000L,
            deferred = deferred
        )

        pending.resolve(false)
        pending.resolve(true)

        assertFalse(deferred.await())
    }

    @Test
    fun readinessStatus_liveControlReadyRequiresAccessibilityAndProviderKey() {
        assertFalse(ReadinessStatus().liveControlReady)
        assertFalse(ReadinessStatus(accessibilityEnabled = true, providerKeyReady = false).liveControlReady)
        assertFalse(ReadinessStatus(accessibilityEnabled = false, providerKeyReady = true).liveControlReady)
        assertTrue(ReadinessStatus(accessibilityEnabled = true, providerKeyReady = true).liveControlReady)
        assertTrue(
            ReadinessStatus(
                accessibilityEnabled = true,
                providerKeyReady = true,
                overlayPermissionGranted = false,
                microphoneGranted = false,
                screenCaptureActive = false,
                overlayActive = false
            ).liveControlReady
        )
    }

    @Test
    fun defaultUiState_usesSafeDefaults() {
        val state = SkyTapUiState()
        assertEquals(AgentMode.DRY_RUN, state.config.mode)
        assertEquals(ProviderVendor.DEMO, state.config.providerVendor)
        assertFalse(state.config.touchModeAllowed)
        assertTrue(state.config.confirmationsEnabled)
        assertTrue(state.config.hidePasswordManagers)
        assertFalse(state.config.speakReplies)
        assertEquals(CompanionState.IDLE, state.companionState)
        assertFalse(state.isRunning)
        assertFalse(state.isListening)
        assertNull(state.pendingConfirmation)
        assertFalse(state.readiness.liveControlReady)
    }

    @Test
    fun overlayAnnotations_preserveCoordinatesAndLabels() {
        val ripple = OverlayAnnotation.TapRipple(120f, 340f, "Dry-run tap", dryRun = true)
        val swipe = OverlayAnnotation.SwipeArrow(10f, 20f, 30f, 40f)
        val circle = OverlayAnnotation.GuideCircle(50f, 60f, 25f)
        val highlight = OverlayAnnotation.GuideHighlight(10f, 20f, 100f, 80f)
        val pointer = OverlayAnnotation.GuidePointer(15f, 25f, "Tap here")

        assertEquals(120f, ripple.x)
        assertTrue(ripple.dryRun)
        assertEquals(40f, swipe.y2)
        assertEquals(25f, circle.radius)
        assertEquals(100f, highlight.w)
        assertEquals("Tap here", pointer.label)
    }

    @Test
    fun serviceCompanions_startDisconnectedWithNoStaleReferences() {
        assertNull(SkyTapAccessibilityService.current())
        assertFalse(SkyTapAccessibilityService.isConnected.value)
        assertEquals("", SkyTapAccessibilityService.foregroundPackage.value)

        assertNull(ScreenCaptureService.current())
        assertFalse(ScreenCaptureService.isCapturing.value)

        assertNull(FloatingCompanionService.current())
        assertFalse(FloatingCompanionService.isRunning.value)
    }

    @Test
    fun redactUrlForLog_stripsQueryFragmentsUserinfoAndSensitiveSchemes() {
        assertEquals(
            "https://example.com/auth?[redacted]",
            SkyTapAccessibilityService.redactUrlForLog("https://example.com/auth?token=secret123&user=alice")
        )
        assertEquals(
            "http://example.org/reset?[redacted]",
            SkyTapAccessibilityService.redactUrlForLog("http://user:pass@example.org/reset#otp=9999")
        )
        assertEquals(
            "https://example.com/docs/intro",
            SkyTapAccessibilityService.redactUrlForLog("https://example.com/docs/intro")
        )
        assertEquals(
            "mailto:[redacted]",
            SkyTapAccessibilityService.redactUrlForLog("mailto:alice@example.com?subject=Secret")
        )
        assertEquals(
            "tel:[redacted]",
            SkyTapAccessibilityService.redactUrlForLog("tel:+15551234567")
        )
        assertEquals(
            "sms:[redacted]",
            SkyTapAccessibilityService.redactUrlForLog("sms:+15551234567?body=OTP123")
        )
        assertEquals(
            "Spotify",
            SkyTapAccessibilityService.redactUrlForLog("  Spotify  ")
        )
    }

    @Test
    fun sanitizeCoord_clampsNegativeNaNAndInfiniteToZero() {
        assertEquals(0f, SkyTapAccessibilityService.sanitizeCoord(-42f))
        assertEquals(0f, SkyTapAccessibilityService.sanitizeCoord(Float.NaN))
        assertEquals(0f, SkyTapAccessibilityService.sanitizeCoord(Float.POSITIVE_INFINITY))
        assertEquals(0f, SkyTapAccessibilityService.sanitizeCoord(Float.NEGATIVE_INFINITY))
        assertEquals(320.5f, SkyTapAccessibilityService.sanitizeCoord(320.5f))
    }

    @Test
    fun scoreCandidate_prefersEditableLeafOverParentWrapperAndEnforcesPasswordMatch() {
        val bounds = RectPx(100, 200, 900, 320)
        val target = UiElement(
            id = 1,
            role = "textfield",
            viewId = "com.app:id/search_box",
            bounds = bounds,
            clickable = true,
            editable = true,
            isPassword = false
        )

        val wrapperScore = SkyTapAccessibilityService.scoreCandidate(
            target = target,
            candidateBounds = bounds,
            candidateViewId = "",
            candidateClassName = "android.widget.FrameLayout",
            candidateClickable = false,
            candidateEditable = false,
            candidateScrollable = false,
            candidateIsPassword = false,
            depth = 2,
            requiredCapability = SkyTapAccessibilityService.NodeCapability.EDITABLE
        )
        val editTextScore = SkyTapAccessibilityService.scoreCandidate(
            target = target,
            candidateBounds = bounds,
            candidateViewId = "com.app:id/search_box",
            candidateClassName = "android.widget.EditText",
            candidateClickable = true,
            candidateEditable = true,
            candidateScrollable = false,
            candidateIsPassword = false,
            depth = 4,
            requiredCapability = SkyTapAccessibilityService.NodeCapability.EDITABLE
        )
        val passwordMismatchScore = SkyTapAccessibilityService.scoreCandidate(
            target = target,
            candidateBounds = bounds,
            candidateViewId = "com.app:id/search_box",
            candidateClassName = "android.widget.EditText",
            candidateClickable = true,
            candidateEditable = true,
            candidateScrollable = false,
            candidateIsPassword = true,
            depth = 4,
            requiredCapability = SkyTapAccessibilityService.NodeCapability.EDITABLE
        )

        assertTrue(editTextScore > wrapperScore)
        assertEquals(Int.MIN_VALUE, passwordMismatchScore)
    }

    @Test
    fun addAppNoteToMap_enforcesPackageCapWithoutBlockingExistingPackages() {
        var map = emptyMap<String, List<String>>()

        // Fill up to exactly 10 distinct packages
        for (i in 1..10) {
            map = SkyTapController.addAppNoteToMap(map, "com.example.app$i", "Note 1")
        }
        assertEquals(10, map.size)

        // 11th distinct package must be rejected
        val after11th = SkyTapController.addAppNoteToMap(map, "com.example.app11", "Note 1")
        assertEquals(10, after11th.size)
        assertFalse("com.example.app11" in after11th)

        // Adding notes to an existing package must still succeed up to 5 notes
        var updated = after11th
        for (n in 2..5) {
            updated = SkyTapController.addAppNoteToMap(updated, "com.example.app1", "Note $n")
        }
        assertEquals(5, updated["com.example.app1"]?.size)

        // 6th note on the same package must be rejected
        val after6thNote = SkyTapController.addAppNoteToMap(updated, "com.example.app1", "Note 6")
        assertEquals(5, after6thNote["com.example.app1"]?.size)

        // Blank package or blank note must be ignored
        assertEquals(after6thNote, SkyTapController.addAppNoteToMap(after6thNote, "   ", "Valid"))
        assertEquals(after6thNote, SkyTapController.addAppNoteToMap(after6thNote, "com.example.app1", "   "))
    }

    @Test
    fun localRunHistoryStore_appendsAndTruncatesAtomicallyWithErrorSafety() {
        val dir = tempFolder.newFolder("runs")
        val store = LocalRunHistoryStore(
            runsDir = dir,
            maxFileBytes = 600L,
            keepTailLines = 3
        )

        for (i in 1..12) {
            store.append(
                RunStepLog(
                    timestampMs = 1_000L + i,
                    turn = i,
                    source = "instant",
                    redactedCommand = "scroll down #$i",
                    verdict = "allow",
                    executed = true,
                    message = "Step $i completed",
                    timing = ActionTiming(1, 0, 0, 1, 2, 4)
                )
            )
        }

        // Temp file must not remain after atomic rename
        assertFalse(File(dir, "skytap-runs.jsonl.tmp").exists())

        val recent = store.recent(limit = 10)
        assertTrue(recent.size <= 4)
        assertEquals(12, recent.first().turn)

        // Corrupt lines must be safely skipped without throwing
        File(dir, "skytap-runs.jsonl").appendText("{not-valid-json\n")
        val afterCorrupt = store.recent(limit = 10)
        assertEquals(12, afterCorrupt.first().turn)

        // Clear removes file and recent() returns empty
        store.clear()
        assertTrue(store.recent().isEmpty())

        // If the log path is unreadable/a directory, recent() fails safe with emptyList
        File(dir, "skytap-runs.jsonl").mkdirs()
        assertTrue(store.recent().isEmpty())
    }

    @Test
    fun buildRedactedDiagnosticReport_includesSafeMetadataAndLeaksZeroSecretsOrNotes() {
        val secretNote = "Always use secret-account-9911 and sk-live-secretkey1234567890"
        val privatePkg = "com.secret.banking.vault"
        val customUrl = "https://my-private-lan.local:8443/v1"
        val cfg = com.skytap.core.model.SkyTapConfig(
            providerVendor = ProviderVendor.GEMINI,
            model = "gemini-2.5-flash",
            mode = AgentMode.ASSIST,
            confirmationsEnabled = true,
            confirmTimeoutSec = 10,
            touchModeAllowed = false,
            hidePasswordManagers = true,
            privateAppPackage = privatePkg,
            customBaseUrl = customUrl,
            appNotes = mapOf("com.example.mail" to listOf(secretNote)),
            animationSpeed = "fast",
            actionPace = "careful",
            orbSize = "compact",
            showGuideDrawings = false,
            themeMode = "dark",
            speakReplies = true,
            ttsSpeechRate = 1.25f,
            autoListenOnAsk = true
        )
        val readiness = ReadinessStatus(
            accessibilityEnabled = true,
            overlayPermissionGranted = true,
            microphoneGranted = false,
            screenCaptureActive = true,
            overlayActive = true,
            providerKeyReady = true
        )

        val report = SkyTapController.formatRedactedDiagnosticReport(
            apiLevel = 35,
            androidRelease = "15",
            appVersionName = "0.1.0",
            appVersionCode = 1,
            config = cfg,
            readiness = readiness,
            savedKeyVendorCount = 2
        )

        // Expected safe telemetry present
        assertTrue(report.contains("API 35"))
        assertTrue(report.contains("0.1.0 (1)"))
        assertTrue(report.contains("mode: ASSIST"))
        assertTrue(report.contains("provider_vendor: gemini"))
        assertTrue(report.contains("provider_model: gemini-2.5-flash"))
        assertTrue(report.contains("readiness.accessibility: true"))
        assertTrue(report.contains("readiness.microphone: false"))
        assertTrue(report.contains("readiness.screen_capture: true"))
        assertTrue(report.contains("animation_speed: fast"))
        assertTrue(report.contains("action_pace: careful"))
        assertTrue(report.contains("private_mode_active: true"))
        assertTrue(report.contains("app_notes_packages_count: 1"))
        assertTrue(report.contains("saved_key_vendors_count: 2"))

        // Zero secrets, zero app notes, zero package names or custom URLs
        assertFalse(report.contains(secretNote))
        assertFalse(report.contains("sk-live-secretkey1234567890"))
        assertFalse(report.contains("secret-account-9911"))
        assertFalse(report.contains(privatePkg))
        assertFalse(report.contains("com.example.mail"))
        assertFalse(report.contains(customUrl))
    }

    @Test
    fun skyTapConfig_jsonRoundTripPreservesAllParityFieldsAndSafeDefaults() {
        val original = com.skytap.core.model.SkyTapConfig(
            providerVendor = ProviderVendor.OPENROUTER,
            model = "google/gemini-2.5-flash",
            mode = AgentMode.ASSIST,
            confirmationsEnabled = true,
            touchModeAllowed = true,
            hidePasswordManagers = true,
            speakReplies = true,
            sttLanguage = "en-IN",
            maxTurns = 10,
            privateAppPackage = "com.example.chat",
            ollamaBaseUrl = "http://192.168.1.10:11434/v1",
            customBaseUrl = "http://192.168.1.10:8000/v1",
            onboardingComplete = true,
            privacyConsentAccepted = true,
            appNotes = mapOf("com.example.chat" to listOf("Prefer search icon")),
            confirmTimeoutSec = 15,
            maxRunSeconds = 180,
            ttsSpeechRate = 1.3f,
            ttsVoiceName = "en-us-x-sfg-local",
            autoListenOnAsk = true,
            animationSpeed = "fast",
            actionPace = "careful",
            orbSize = "large",
            showGuideDrawings = false,
            themeMode = "light",
            orbEdge = "right",
            orbYFraction = 0.62f
        )

        val raw = original.toJson()
        val decoded = com.skytap.core.model.SkyTapConfig.fromJson(raw)
        assertEquals(original, decoded)

        // Legacy/partial JSON must decode safely with DRY_RUN safe defaults
        val legacy = com.skytap.core.model.SkyTapConfig.fromJson("""{"providerVendor":"DEMO"}""")
        assertEquals(AgentMode.DRY_RUN, legacy.mode)
        assertEquals(10, legacy.confirmTimeoutSec)
        assertEquals(120, legacy.maxRunSeconds)
        assertEquals("normal", legacy.animationSpeed)
        assertEquals("normal", legacy.actionPace)
        assertEquals("system", legacy.themeMode)
        assertTrue(legacy.showGuideDrawings)
        assertFalse(legacy.touchModeAllowed)
        assertTrue(legacy.hidePasswordManagers)
    }

    @Test
    fun accessibilityStaleTargetAndDialogSorting_behaveSafely() {
        assertEquals(
            "stale_target: element #7 no longer on screen",
            SkyTapAccessibilityService.staleTargetMessage(7)
        )
        assertFalse(SkyTapAccessibilityService.shouldFallbackToGestureOnMissingNode(AgentMode.ASSIST))
        assertFalse(SkyTapAccessibilityService.shouldFallbackToGestureOnMissingNode(AgentMode.DRY_RUN))
        assertFalse(SkyTapAccessibilityService.shouldFallbackToGestureOnMissingNode(AgentMode.GUIDE))
        assertTrue(SkyTapAccessibilityService.shouldFallbackToGestureOnMissingNode(AgentMode.TOUCH))
        assertTrue(SkyTapAccessibilityService.currentUiChangeSeq() >= 0L)
        assertEquals(120, SkyTapAccessibilityService.MAX_ELEMENTS)

        val raw = (1..130).map { i ->
            UiElement(
                id = i,
                role = "button",
                text = "Item $i",
                bounds = RectPx(0, i * 10, 100, i * 10 + 10),
                clickable = true,
                inDialog = (i == 125 || i == 128),
                enabled = i != 128,
                checked = i == 125
            )
        }
        val prioritized = SkyTapAccessibilityService.prioritizeDialogElements(raw)
        assertEquals(120, prioritized.size)
        assertTrue(prioritized[0].inDialog)
        assertEquals("Item 125", prioritized[0].text)
        assertEquals(1, prioritized[0].id)
        assertTrue(prioritized[0].checked)
        assertTrue(prioritized[0].enabled)
        assertTrue(prioritized[1].inDialog)
        assertEquals("Item 128", prioritized[1].text)
        assertEquals(2, prioritized[1].id)
        assertFalse(prioritized[1].enabled)
        assertFalse(prioritized[2].inDialog)
        assertEquals(3, prioritized[2].id)
    }

    @Test
    fun extendedUiStateAndModels_preserveDefaultsAndHelpers() {
        val state = SkyTapUiState()
        assertNull(state.answerCard)
        assertNull(state.confirmTarget)
        assertFalse(state.hasGuideMarks)
        assertNull(state.runStartedAtMs)
        assertNull(state.visionHintBanner)
        assertEquals(0, state.sessionHistoryCount)

        val appInfo = com.skytap.mobile.controller.InstalledAppInfo("com.whatsapp", "WhatsApp")
        assertEquals("com.whatsapp", appInfo.packageName)
        assertEquals("WhatsApp", appInfo.label)

        val card = com.skytap.mobile.controller.AnswerCardState(markdown = "**Done**", isError = false)
        assertEquals("**Done**", card.markdown)
        assertFalse(card.isError)

        val confirmTarget = com.skytap.core.agent.ConfirmTarget(
            bounds = RectPx(10, 20, 110, 80),
            pointX = 60,
            pointY = 50,
            label = "Pay Now"
        )
        val pending = PendingConfirmation(
            summary = "Tap Pay Now",
            reason = "Payment",
            alwaysAsk = true,
            timeoutMs = 10_000L,
            deferred = CompletableDeferred(),
            target = confirmTarget,
            timeoutSec = 10
        )
        assertEquals(confirmTarget, pending.target)
        assertEquals(10, pending.timeoutSec)
        assertTrue(pending.shownAtMs > 0L)
    }

    @Test
    fun controllerPureHelpers_pruneSessionHistoryAndRedactGoals() {
        val now = 10_000_000L
        val ttl = SkyTapController.SESSION_HISTORY_TTL_MS
        val entries = listOf(
            com.skytap.core.model.SessionHistoryEntry("old", "ok", AgentMode.ASSIST, now - ttl - 1),
            com.skytap.core.model.SessionHistoryEntry("wrong mode", "ok", AgentMode.GUIDE, now - 1_000L)
        ) + (1..8).map { i ->
            com.skytap.core.model.SessionHistoryEntry("goal $i", "outcome $i", AgentMode.ASSIST, now - (10 - i) * 1_000L)
        }

        val pruned = SkyTapController.pruneSessionHistory(entries, AgentMode.ASSIST, now)
        assertEquals(6, pruned.size)
        assertEquals("goal 3", pruned.first().goal)
        assertEquals("goal 8", pruned.last().goal)

        assertEquals("type [redacted]", SkyTapController.redactGoalForSessionHistory("type my secret password 1234"))
        assertEquals("type [redacted]", SkyTapController.redactGoalForSessionHistory("please enter OTP 998877"))
        assertEquals("type [redacted]", SkyTapController.redactGoalForSessionHistory("type \"line1\nsecret line2\""))
        assertFalse(
            SkyTapController.redactGoalForSessionHistory("check key sk-abc123456789012345678901")
                .contains("sk-abc123456789012345678901")
        )

        assertEquals(
            "Hello world Click here",
            SkyTapController.cleanMarkdownForInsertion("**Hello** `world`\n[Click here](https://evil.example)")
        )
        assertEquals(320L, SkyTapController.quietWindowForPace("careful"))
        assertEquals(180L, SkyTapController.quietWindowForPace("normal"))
        assertEquals(100L, SkyTapController.quietWindowForPace("fast"))
    }

    @Test
    fun accessibilityImeAndSearchSubmitMatchers_allowSearchAndRejectRiskyButtons() {
        assertTrue(SkyTapAccessibilityService.isSafeImeActionKey("", "Search", "com.google.android.inputmethod.latin:id/key_pos_ime_action"))
        assertTrue(SkyTapAccessibilityService.isSafeImeActionKey("Go", "", ""))
        assertTrue(SkyTapAccessibilityService.isSafeImeActionKey("", "Enter", ""))
        assertFalse(SkyTapAccessibilityService.isSafeImeActionKey("Send", "Send message", ""))
        assertFalse(SkyTapAccessibilityService.isSafeImeActionKey("Pay", "", ""))
        assertFalse(SkyTapAccessibilityService.isSafeImeActionKey("Delete", "", ""))

        assertTrue(SkyTapAccessibilityService.isSafeSearchSubmitButton("", "Search", "com.google.android.youtube:id/search_go_btn"))
        assertTrue(SkyTapAccessibilityService.isSafeSearchSubmitButton("Search", "", ""))
        assertFalse(SkyTapAccessibilityService.isSafeSearchSubmitButton("", "Voice search", "com.google.android.youtube:id/voice_search"))
        assertFalse(SkyTapAccessibilityService.isSafeSearchSubmitButton("", "Clear search query", ""))
        assertFalse(SkyTapAccessibilityService.isSafeSearchSubmitButton("Send", "", ""))

        assertTrue(SkyTapAccessibilityService.isChatPackage("com.whatsapp"))
        assertFalse(SkyTapAccessibilityService.isChatPackage("com.google.android.youtube"))
        assertTrue(SkyTapAccessibilityService.isSafeChatSendButton("", "Send", "com.whatsapp:id/send"))
        assertFalse(SkyTapAccessibilityService.isSafeChatSendButton("", "Voice message", "com.whatsapp:id/voice_note_btn"))

        val exactScore = SkyTapAccessibilityService.scoreSearchSuggestion("food vlogs", "food vlogs", 240, true)
        val partialScore = SkyTapAccessibilityService.scoreSearchSuggestion("food vlogs", "food vlogs india", 360, true)
        val unrelatedScore = SkyTapAccessibilityService.scoreSearchSuggestion("food vlogs", "Settings", 240, true)
        assertTrue(exactScore > partialScore)
        assertTrue(partialScore > 0)
        assertEquals(Int.MIN_VALUE, unrelatedScore)
    }

    @Test
    fun resolveSystemSettingsAction_mapsHumanNamesAndRejectsRegularApps() {
        assertEquals(
            Settings.ACTION_LOCATION_SOURCE_SETTINGS,
            SkyTapAccessibilityService.resolveSystemSettingsAction("Location Settings")
        )
        assertEquals(
            Settings.ACTION_LOCATION_SOURCE_SETTINGS,
            SkyTapAccessibilityService.resolveSystemSettingsAction("  gps  ")
        )
        assertEquals(
            Settings.ACTION_WIFI_SETTINGS,
            SkyTapAccessibilityService.resolveSystemSettingsAction("Wi-Fi Settings")
        )
        assertEquals(
            Settings.ACTION_WIFI_SETTINGS,
            SkyTapAccessibilityService.resolveSystemSettingsAction("wifi")
        )
        assertEquals(
            Settings.ACTION_BLUETOOTH_SETTINGS,
            SkyTapAccessibilityService.resolveSystemSettingsAction("Bluetooth")
        )
        assertEquals(
            Settings.ACTION_BATTERY_SAVER_SETTINGS,
            SkyTapAccessibilityService.resolveSystemSettingsAction("Battery Settings")
        )
        assertEquals(
            Settings.ACTION_DISPLAY_SETTINGS,
            SkyTapAccessibilityService.resolveSystemSettingsAction("Brightness Settings")
        )
        assertEquals(
            Settings.ACTION_AIRPLANE_MODE_SETTINGS,
            SkyTapAccessibilityService.resolveSystemSettingsAction("Airplane Mode")
        )
        assertEquals(
            Settings.ACTION_SETTINGS,
            SkyTapAccessibilityService.resolveSystemSettingsAction("Settings")
        )
        assertEquals(
            Settings.ACTION_SETTINGS,
            SkyTapAccessibilityService.resolveSystemSettingsAction("System Settings")
        )
        assertNull(SkyTapAccessibilityService.resolveSystemSettingsAction("YouTube"))
        assertNull(SkyTapAccessibilityService.resolveSystemSettingsAction("Google Maps"))
        assertNull(SkyTapAccessibilityService.resolveSystemSettingsAction("   "))
    }

    @Test
    fun resolveAppAliasCandidates_resolvesCommonAliasesAndPreservesUnknownApps() {
        val maps = SkyTapAccessibilityService.resolveAppAliasCandidates("Google Maps")
        assertEquals(listOf("com.google.android.apps.maps", "Maps", "Google Maps"), maps)

        val google = SkyTapAccessibilityService.resolveAppAliasCandidates("Google")
        assertEquals(
            listOf("com.google.android.googlequicksearchbox", "Google", "com.android.chrome", "Chrome"),
            google
        )

        val browser = SkyTapAccessibilityService.resolveAppAliasCandidates("Browser")
        assertEquals(
            listOf("com.android.chrome", "Chrome", "Browser", "Samsung Internet", "Firefox"),
            browser
        )

        val whatsapp = SkyTapAccessibilityService.resolveAppAliasCandidates("wa")
        assertEquals(listOf("com.whatsapp", "com.whatsapp.w4b", "WhatsApp", "wa"), whatsapp)

        val youtube = SkyTapAccessibilityService.resolveAppAliasCandidates("YouTube")
        assertEquals(listOf("com.google.android.youtube", "YouTube"), youtube)

        val unknown = SkyTapAccessibilityService.resolveAppAliasCandidates("Spotify")
        assertEquals(listOf("Spotify"), unknown)

        assertTrue(SkyTapAccessibilityService.resolveAppAliasCandidates("   ").isEmpty())
    }

    @Test
    fun shouldUseWindowAsActive_acceptsSystemShadesAndDialogsAndRejectsImeAndOverlays() {
        val ownPkg = "com.skytap.mobile"

        // Reject soft keyboard and accessibility overlays
        assertFalse(
            SkyTapAccessibilityService.shouldUseWindowAsActive(
                windowType = AccessibilityWindowInfo.TYPE_INPUT_METHOD,
                pkg = "com.google.android.inputmethod.latin",
                ownPackageName = ownPkg,
                hasOtherAppWindow = true
            )
        )
        assertFalse(
            SkyTapAccessibilityService.shouldUseWindowAsActive(
                windowType = AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
                pkg = ownPkg,
                ownPackageName = ownPkg,
                hasOtherAppWindow = true
            )
        )

        // Reject SkyTap's own floating overlay when another app is behind it
        assertFalse(
            SkyTapAccessibilityService.shouldUseWindowAsActive(
                windowType = AccessibilityWindowInfo.TYPE_APPLICATION,
                pkg = ownPkg,
                ownPackageName = ownPkg,
                hasOtherAppWindow = true
            )
        )
        // Allow SkyTap itself when no other app window is behind it
        assertTrue(
            SkyTapAccessibilityService.shouldUseWindowAsActive(
                windowType = AccessibilityWindowInfo.TYPE_APPLICATION,
                pkg = ownPkg,
                ownPackageName = ownPkg,
                hasOtherAppWindow = false
            )
        )

        // Accept normal foreground apps
        assertTrue(
            SkyTapAccessibilityService.shouldUseWindowAsActive(
                windowType = AccessibilityWindowInfo.TYPE_APPLICATION,
                pkg = "com.google.android.youtube",
                ownPackageName = ownPkg,
                hasOtherAppWindow = true
            )
        )

        // Accept TYPE_SYSTEM windows (Quick Settings, Notification Shade, permission dialogs)
        assertTrue(
            SkyTapAccessibilityService.shouldUseWindowAsActive(
                windowType = AccessibilityWindowInfo.TYPE_SYSTEM,
                pkg = "com.android.systemui",
                ownPackageName = ownPkg,
                hasOtherAppWindow = true
            )
        )
        assertTrue(
            SkyTapAccessibilityService.shouldUseWindowAsActive(
                windowType = AccessibilityWindowInfo.TYPE_SYSTEM,
                pkg = "com.google.android.permissioncontroller",
                ownPackageName = ownPkg,
                hasOtherAppWindow = true
            )
        )

        // Expanded system window detection: Quick Settings shade vs thin status/nav bar
        assertTrue(
            SkyTapAccessibilityService.isExpandedSystemWindow(
                windowType = AccessibilityWindowInfo.TYPE_SYSTEM,
                boundsHeight = 1200,
                screenHeight = 2400
            )
        )
        assertFalse(
            SkyTapAccessibilityService.isExpandedSystemWindow(
                windowType = AccessibilityWindowInfo.TYPE_SYSTEM,
                boundsHeight = 96,
                screenHeight = 2400
            )
        )
        assertFalse(
            SkyTapAccessibilityService.isExpandedSystemWindow(
                windowType = AccessibilityWindowInfo.TYPE_APPLICATION,
                boundsHeight = 2400,
                screenHeight = 2400
            )
        )
    }
}


