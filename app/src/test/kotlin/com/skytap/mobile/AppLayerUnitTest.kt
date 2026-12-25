package com.skytap.mobile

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
}

