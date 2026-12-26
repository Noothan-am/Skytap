package com.skytap.mobile.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.skytap.core.model.ActionTiming
import com.skytap.core.model.AgentMode
import com.skytap.core.model.CompanionState
import com.skytap.core.model.ProviderVendor
import com.skytap.core.model.RunStepLog
import com.skytap.mobile.R
import com.skytap.mobile.controller.AnswerCardState
import com.skytap.mobile.controller.InstalledAppInfo
import com.skytap.mobile.controller.PendingConfirmation
import com.skytap.mobile.controller.SkyTapController
import com.skytap.mobile.controller.SkyTapUiState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private val CLOCK_OBS_COLOR = Color(0xFF38BDF8)
private val CLOCK_NET_COLOR = Color(0xFF818CF8)
private val CLOCK_LLM_COLOR = Color(0xFFA855F7)
private val CLOCK_GATE_COLOR = Color(0xFFF59E0B)
private val CLOCK_ACT_COLOR = Color(0xFF10B981)

private val MD_LINK_REGEX = Regex("\\[([^\\]]+)]\\([^)]*\\)")
private val RAW_URL_REGEX = Regex("https?://\\S+")
private val MD_HEADING_REGEX = Regex("(?m)^#{1,6}\\s*")
private val MD_INLINE_REGEX = Regex("[`*_~]+")

@Composable
private fun isLightTheme(): Boolean = MaterialTheme.colorScheme.background.luminance() > 0.5f

@Composable
private fun amberAccentColor(): Color = if (isLightTheme()) Color(0xFFB45309) else AmberWarn

@Composable
private fun amberSurfaceColor(): Color = if (isLightTheme()) Color(0xFFFEF3C7) else Color(0xFF3B2306)

@Composable
fun SkyTapApp(
    controller: SkyTapController,
    uiState: SkyTapUiState,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onToggleOverlayService: (Boolean) -> Unit,
    onToggleScreenCapture: (Boolean) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var selectedTab by remember { mutableIntStateOf(0) }
    var highlightSafetySection by remember { mutableStateOf(false) }

    // In-app confirmation modal mirroring the floating Confirmation Pill with 500ms settle guard + countdown
    uiState.pendingConfirmation?.let { pending ->
        InAppConfirmDialog(pending = pending)
    }

    Scaffold(
        containerColor = colors.background,
        bottomBar = {
            NavigationBar(containerColor = colors.surface) {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = {
                        selectedTab = 0
                        highlightSafetySection = false
                    },
                    icon = { Icon(Icons.Default.Home, contentDescription = "Companion") },
                    label = { Text("Companion") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.Settings, contentDescription = "Settings") },
                    label = { Text("Settings") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = {
                        selectedTab = 2
                        highlightSafetySection = false
                    },
                    icon = { Icon(Icons.Default.History, contentDescription = "History") },
                    label = { Text("History") }
                )
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when (selectedTab) {
                0 -> CompanionHomeTab(
                    controller = controller,
                    uiState = uiState,
                    onToggleOverlayService = onToggleOverlayService,
                    onToggleScreenCapture = onToggleScreenCapture,
                    onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                    onOpenOverlaySettings = onOpenOverlaySettings,
                    onRequestMicPermission = onRequestMicPermission,
                    onJumpToSettings = { highlightSafety ->
                        highlightSafetySection = highlightSafety
                        selectedTab = 1
                    }
                )

                1 -> SettingsTab(
                    controller = controller,
                    uiState = uiState,
                    highlightSafetySection = highlightSafetySection,
                    onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                    onOpenOverlaySettings = onOpenOverlaySettings,
                    onRequestMicPermission = onRequestMicPermission,
                    onToggleScreenCapture = onToggleScreenCapture
                )

                else -> HistoryTab(
                    steps = uiState.recentHistory,
                    onClear = { controller.clearHistory() },
                    onReplayInDryRun = { goal ->
                        controller.replayInDryRun(goal)
                        selectedTab = 0
                    }
                )
            }
        }
    }
}

@Composable
private fun InAppConfirmDialog(pending: PendingConfirmation) {
    val colors = MaterialTheme.colorScheme
    val warnAccent = amberAccentColor()
    val totalMs = remember(pending) {
        if (pending.timeoutMs > 0L) pending.timeoutMs else pending.timeoutSec.coerceAtLeast(1) * 1_000L
    }
    var nowUptimeMs by remember(pending) { mutableLongStateOf(currentUptimeMillis()) }

    LaunchedEffect(pending) {
        while (true) {
            nowUptimeMs = currentUptimeMillis()
            val elapsed = (nowUptimeMs - pending.shownAtMs).coerceAtLeast(0L)
            if (elapsed >= totalMs) {
                break
            }
            delay(100L)
        }
    }

    val elapsedMs = (nowUptimeMs - pending.shownAtMs).coerceAtLeast(0L)
    val isSettling = elapsedMs < 500L
    val remainingSec = (((totalMs - elapsedMs).coerceAtLeast(0L) + 999L) / 1_000L)
        .toInt()
        .coerceIn(0, pending.timeoutSec.coerceAtLeast(1))

    AlertDialog(
        onDismissRequest = { pending.resolve(false) },
        containerColor = colors.surface,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    tint = warnAccent
                )
                Text(
                    text = if (pending.alwaysAsk) "Security Confirmation Required" else "Confirm Action",
                    color = warnAccent,
                    fontWeight = FontWeight.Bold,
                    fontSize = 17.sp
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = pending.summary,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface
                )
                Text(
                    text = pending.reason,
                    color = colors.onSurfaceVariant,
                    fontSize = 13.sp
                )
                Text(
                    text = "Auto-cancels in ${remainingSec}s (no answer = cancel)",
                    color = colors.onSurfaceVariant,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
                if (pending.alwaysAsk) {
                    Text(
                        text = "Credentials, payments, and destructive actions always ask for confirmation.",
                        color = warnAccent,
                        fontSize = 12.sp
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (currentUptimeMillis() - pending.shownAtMs >= 500L) {
                        pending.resolve(true)
                    }
                },
                enabled = !isSettling,
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.primary,
                    disabledContainerColor = colors.primary.copy(alpha = 0.35f)
                )
            ) {
                Text(
                    text = if (isSettling) "Wait…" else "Confirm Now (${remainingSec}s)",
                    color = colors.onPrimary,
                    fontWeight = FontWeight.Bold
                )
            }
        },
        dismissButton = {
            TextButton(onClick = { pending.resolve(false) }) {
                Text("Cancel", color = colors.onSurface)
            }
        }
    )
}

@Composable
private fun CompanionHomeTab(
    controller: SkyTapController,
    uiState: SkyTapUiState,
    onToggleOverlayService: (Boolean) -> Unit,
    onToggleScreenCapture: (Boolean) -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onJumpToSettings: (highlightSafety: Boolean) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val warnAccent = amberAccentColor()
    val warnSurface = amberSurfaceColor()
    var commandText by remember { mutableStateOf("") }

    // Live elapsed timer for active runs
    var elapsedSec by remember(uiState.runStartedAtMs, uiState.isRunning) { mutableLongStateOf(0L) }
    LaunchedEffect(uiState.isRunning, uiState.runStartedAtMs) {
        val started = uiState.runStartedAtMs
        if (uiState.isRunning && started != null) {
            while (true) {
                elapsedSec = ((System.currentTimeMillis() - started) / 1_000L).coerceAtLeast(0L)
                delay(500L)
            }
        } else {
            elapsedSec = 0L
        }
    }

    val badgeColor = when (uiState.companionState) {
        CompanionState.IDLE -> colors.primary
        CompanionState.LISTENING -> colors.primary
        CompanionState.THINKING -> Color(0xFF818CF8)
        CompanionState.ACTING -> colors.tertiary
        CompanionState.CONFIRMING -> warnAccent
        CompanionState.GUIDING -> colors.secondary
        CompanionState.PAUSED -> warnAccent
        CompanionState.ERROR -> colors.error
        CompanionState.DONE -> colors.tertiary
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header + Live Privacy Status Banner + STOP
        item(key = "header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = "SkyTap",
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.primary
                    )
                    val dest = if (uiState.config.providerVendor == ProviderVendor.DEMO) {
                        "Offline Demo (nothing leaves phone)"
                    } else {
                        "Screen -> ${uiState.config.providerVendor.displayName} (${uiState.config.model})"
                    }
                    Text(
                        text = dest,
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (uiState.isRunning || uiState.isListening) {
                    Button(
                        onClick = { controller.emergencyStop() },
                        colors = ButtonDefaults.buttonColors(containerColor = colors.error)
                    ) {
                        Icon(Icons.Default.Stop, contentDescription = "Stop", tint = colors.onError)
                        Spacer(Modifier.width(4.dp))
                        Text("STOP", color = colors.onError, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Readiness Strip: 5 compact tappable pills
        item(key = "readiness_strip") {
            val r = uiState.readiness
            val modelReady = uiState.config.providerVendor != ProviderVendor.DEMO && r.providerKeyReady
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ReadinessPill(
                    label = "Accessibility",
                    ready = r.accessibilityEnabled,
                    onClick = {
                        if (!r.accessibilityEnabled) onOpenAccessibilitySettings()
                    }
                )
                ReadinessPill(
                    label = "Overlay",
                    ready = r.overlayPermissionGranted && r.overlayActive,
                    onClick = {
                        if (!r.overlayPermissionGranted) onOpenOverlaySettings()
                        else if (!r.overlayActive) onToggleOverlayService(true)
                    }
                )
                ReadinessPill(
                    label = "Vision",
                    ready = r.screenCaptureActive,
                    onClick = {
                        if (!r.screenCaptureActive) onToggleScreenCapture(true)
                    }
                )
                ReadinessPill(
                    label = "Mic",
                    ready = r.microphoneGranted,
                    onClick = {
                        if (!r.microphoneGranted) onRequestMicPermission()
                    }
                )
                ReadinessPill(
                    label = if (uiState.config.providerVendor == ProviderVendor.DEMO) "Model: Demo" else "Model Key",
                    ready = modelReady,
                    onClick = {
                        if (!modelReady) onJumpToSettings(false)
                    }
                )
            }
        }

        // Amber Model Offer Banner
        if (uiState.config.providerVendor == ProviderVendor.DEMO || !uiState.readiness.providerKeyReady) {
            item(key = "amber_model_banner") {
                val bannerText = if (uiState.config.providerVendor == ProviderVendor.DEMO) {
                    "Running in Offline Demo — add an API key or Ollama to control real apps"
                } else {
                    "${uiState.config.providerVendor.displayName} needs an API key — add one in Settings to run live"
                }
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = warnSurface,
                    border = BorderStroke(1.dp, warnAccent.copy(alpha = 0.6f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onJumpToSettings(false) }
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = warnAccent,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = bannerText,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.onSurface,
                            modifier = Modifier.weight(1f),
                            lineHeight = 17.sp
                        )
                        TextButton(onClick = { onJumpToSettings(false) }) {
                            Text("Configure", color = warnAccent, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        // Dismissible Vision Hint Banner
        uiState.visionHintBanner?.let { hintText ->
            item(key = "vision_hint_banner") {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = colors.primaryContainer,
                    border = BorderStroke(1.dp, colors.primary.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = hintText,
                            fontSize = 12.sp,
                            color = colors.onPrimaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { onToggleScreenCapture(true) }) {
                            Text("Enable Vision", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                        IconButton(onClick = { controller.dismissVisionHint() }) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Dismiss vision hint",
                                tint = colors.onPrimaryContainer,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }

        // Companion State Card with Live Elapsed Run Timer
        item(key = "companion_state") {
            Card(
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(9.dp)
                                    .clip(CircleShape)
                                    .background(badgeColor)
                            )
                            Text(
                                text = uiState.companionState.name,
                                color = badgeColor,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp
                            )
                            if (uiState.isRunning && uiState.runStartedAtMs != null) {
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = colors.surface
                                ) {
                                    Text(
                                        text = formatElapsedDuration(elapsedSec),
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.primary,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }

                        if (uiState.hasGuideMarks) {
                            TextButton(
                                onClick = { controller.clearGuideMarks() },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                            ) {
                                Text("Clear Guide ✕", fontSize = 11.sp, color = colors.secondary)
                            }
                        } else {
                            Text(
                                text = "Kill switch: Vol Up + Down",
                                color = colors.onSurfaceVariant,
                                fontSize = 11.sp
                            )
                        }
                    }
                    Text(
                        text = if (uiState.isListening && uiState.liveTranscript.isNotBlank()) {
                            "\"${uiState.liveTranscript}\""
                        } else {
                            uiState.latestReply.ifBlank { uiState.statusDetail }
                        },
                        color = colors.onSurface,
                        fontSize = 14.sp
                    )
                }
            }
        }

        // Interactive Answer Card (Copy / Insert / Dismiss, markdown stripped, no clickable URLs)
        uiState.answerCard?.let { card ->
            item(key = "answer_card_${card.id}") {
                InteractiveAnswerCard(
                    card = card,
                    onInsert = { controller.insertAnswerText(card.markdown) },
                    onDismiss = { controller.dismissAnswerCard() }
                )
            }
        }

        // Quick Toggles: Floating Bubble & Screen Vision
        item(key = "quick_toggles") {
            Card(
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = "Floating Companion Orb",
                                color = colors.onSurface,
                                fontWeight = FontWeight.Medium,
                                fontSize = 14.sp
                            )
                            Text(
                                text = "Push-to-talk over any app + floating STOP pill",
                                color = colors.onSurfaceVariant,
                                fontSize = 12.sp
                            )
                        }
                        Switch(
                            checked = uiState.readiness.overlayActive,
                            onCheckedChange = onToggleOverlayService
                        )
                    }

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = "Screen Vision (MediaProjection)",
                                color = colors.onSurface,
                                fontWeight = FontWeight.Medium,
                                fontSize = 14.sp
                            )
                            Text(
                                text = "Streams downscaled frames; blacks out password fields",
                                color = colors.onSurfaceVariant,
                                fontSize = 12.sp
                            )
                        }
                        Switch(
                            checked = uiState.readiness.screenCaptureActive,
                            onCheckedChange = onToggleScreenCapture
                        )
                    }

                    if (!uiState.readiness.accessibilityEnabled) {
                        OutlinedButton(
                            onClick = onOpenAccessibilitySettings,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Enable Accessibility Service for Live App Control", fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        // Mode Switcher + shortDescription + Touch lock hint
        item(key = "mode_selector") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AgentMode.entries.forEach { mode ->
                        val touchLocked = mode == AgentMode.TOUCH && !uiState.config.touchModeAllowed
                        FilterChip(
                            selected = uiState.config.mode == mode,
                            onClick = {
                                if (touchLocked) {
                                    onJumpToSettings(true)
                                } else {
                                    controller.updateConfig { it.copy(mode = mode) }
                                }
                            },
                            leadingIcon = if (touchLocked) {
                                {
                                    Icon(
                                        imageVector = Icons.Default.Lock,
                                        contentDescription = "Locked",
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            } else null,
                            label = { Text(mode.label, fontSize = 13.sp) }
                        )
                    }
                }
                Text(
                    text = uiState.config.mode.shortDescription,
                    fontSize = 12.sp,
                    color = colors.onSurfaceVariant
                )
                if (!uiState.config.touchModeAllowed) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = null,
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = "Touch mode is locked by default.",
                            fontSize = 11.sp,
                            color = colors.onSurfaceVariant
                        )
                        Text(
                            text = "Enable in Safety settings",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.primary,
                            modifier = Modifier.clickable { onJumpToSettings(true) }
                        )
                    }
                }
            }
        }

        // Quick Ask Bar + Mic Button
        item(key = "ask_bar") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = commandText,
                    onValueChange = { commandText = it },
                    placeholder = { Text("Ask SkyTap (e.g. 'scroll down', 'search coffee')…") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = {
                        if (uiState.isListening) controller.voiceManager.stopListening()
                        else controller.startVoiceCommand()
                    },
                    modifier = Modifier.background(
                        if (uiState.isListening) colors.error else colors.surfaceVariant,
                        RoundedCornerShape(14.dp)
                    )
                ) {
                    Icon(
                        imageVector = Icons.Default.Mic,
                        contentDescription = "Push to Talk",
                        tint = if (uiState.isListening) colors.onError else colors.onSurface
                    )
                }
                IconButton(
                    onClick = {
                        if (commandText.isNotBlank()) {
                            controller.submitCommand(commandText)
                            commandText = ""
                        }
                    },
                    modifier = Modifier.background(colors.primary, RoundedCornerShape(14.dp))
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Send,
                        contentDescription = "Send",
                        tint = colors.onPrimary
                    )
                }
            }
        }

        // Instant Demo Chips
        item(key = "demo_chips") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(
                    "scroll down",
                    "search for flights",
                    "guide me",
                    "pay now",
                    "go back"
                ).forEach { sample ->
                    OutlinedButton(onClick = { controller.submitCommand(sample) }) {
                        Text(sample, fontSize = 12.sp)
                    }
                }
            }
        }

        // Live Step Feed header
        item(key = "steps_header") {
            Text(
                text = "Execution Steps",
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface
            )
        }

        if (uiState.currentRunSteps.isEmpty()) {
            item(key = "steps_empty") {
                Text(
                    text = "No steps yet. Tap a quick chip above or press the mic to talk.",
                    fontSize = 13.sp,
                    color = colors.onSurfaceVariant
                )
            }
        } else {
            items(uiState.currentRunSteps) { step ->
                StepLogCard(step = step, showClockBar = true)
            }
        }
    }
}

@Composable
private fun ReadinessPill(
    label: String,
    ready: Boolean,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val warnAccent = amberAccentColor()
    val dotColor = if (ready) colors.tertiary else warnAccent
    val bgColor = if (ready) colors.tertiary.copy(alpha = 0.14f) else colors.surfaceVariant
    val borderColor = if (ready) colors.tertiary.copy(alpha = 0.45f) else warnAccent.copy(alpha = 0.55f)

    Surface(
        shape = RoundedCornerShape(999.dp),
        color = bgColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = label,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface
            )
        }
    }
}

@Composable
private fun InteractiveAnswerCard(
    card: AnswerCardState,
    onInsert: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val cleanText = remember(card.markdown) { stripMarkdownSafely(card.markdown) }
    var copiedFeedback by remember(card.id) { mutableStateOf(false) }

    LaunchedEffect(copiedFeedback) {
        if (copiedFeedback) {
            delay(1_500L)
            copiedFeedback = false
        }
    }

    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (card.isError) colors.errorContainer else colors.surfaceVariant
        ),
        border = BorderStroke(
            1.dp,
            if (card.isError) colors.error.copy(alpha = 0.6f) else colors.primary.copy(alpha = 0.5f)
        ),
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(if (card.isError) colors.error else colors.primary),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "S",
                            color = if (card.isError) colors.onError else colors.onPrimary,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 12.sp
                        )
                    }
                    Text(
                        text = if (card.isError) "SkyTap Notice" else "SkyTap Answer",
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        color = if (card.isError) colors.onErrorContainer else colors.onSurface
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Dismiss answer",
                        tint = if (card.isError) colors.onErrorContainer else colors.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            // Plain stripped text only (no clickable URLs)
            Text(
                text = cleanText,
                fontSize = 13.sp,
                lineHeight = 19.sp,
                color = if (card.isError) colors.onErrorContainer else colors.onSurface
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        copyToClipboard(context, "SkyTap answer", cleanText)
                        copiedFeedback = true
                    }
                ) {
                    Icon(
                        imageVector = if (copiedFeedback) Icons.Default.Check else Icons.Default.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(if (copiedFeedback) "Copied" else "Copy", fontSize = 12.sp)
                }

                Button(
                    onClick = onInsert,
                    enabled = !card.isError && cleanText.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = colors.primary)
                ) {
                    Text(
                        text = "Insert",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.onPrimary
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsTab(
    controller: SkyTapController,
    uiState: SkyTapUiState,
    highlightSafetySection: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onToggleScreenCapture: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val cfg = uiState.config

    var modelInput by remember(cfg.providerVendor) {
        mutableStateOf(cfg.model.ifBlank { cfg.providerVendor.defaultModel })
    }
    var apiKeyInput by remember(cfg.providerVendor) { mutableStateOf("") }
    var baseUrlInput by remember(cfg.providerVendor) { mutableStateOf(cfg.baseUrlFor(cfg.providerVendor)) }
    var isTestingProvider by remember(cfg.providerVendor) { mutableStateOf(false) }
    var providerTestResult by remember(cfg.providerVendor) { mutableStateOf<Pair<Boolean, String>?>(null) }
    var discoveredOllamaModels by remember(cfg.providerVendor) { mutableStateOf<List<String>>(emptyList()) }

    var sttLangInput by remember(cfg.sttLanguage) { mutableStateOf(cfg.sttLanguage) }
    var voiceDropdownExpanded by remember { mutableStateOf(false) }
    var availableVoices by remember { mutableStateOf<List<String>>(emptyList()) }

    var installedApps by remember { mutableStateOf<List<InstalledAppInfo>>(emptyList()) }
    var showPrivateAppPicker by remember { mutableStateOf(false) }
    var showNoteAppPicker by remember { mutableStateOf(false) }
    var selectedNoteApp by remember { mutableStateOf<InstalledAppInfo?>(null) }
    var noteTextInput by remember { mutableStateOf("") }
    var pendingDeleteNotePkg by remember { mutableStateOf<String?>(null) }

    var diagnosticCopied by remember { mutableStateOf(false) }

    LaunchedEffect(controller) {
        availableVoices = controller.availableLocalVoices()
        installedApps = controller.installedLaunchableApps()
    }

    LaunchedEffect(diagnosticCopied) {
        if (diagnosticCopied) {
            delay(2_000L)
            diagnosticCopied = false
        }
    }

    val appLabelMap = remember(installedApps) {
        installedApps.associate { it.packageName to it.label }
    }

    if (showPrivateAppPicker) {
        InstalledAppPickerDialog(
            title = "Private Mode App Lock",
            controller = controller,
            selectedPackage = cfg.privateAppPackage,
            onSelect = { app ->
                controller.updateConfig { it.copy(privateAppPackage = app.packageName) }
                showPrivateAppPicker = false
            },
            onDismiss = { showPrivateAppPicker = false }
        )
    }

    if (showNoteAppPicker) {
        InstalledAppPickerDialog(
            title = "Pick App for Notes",
            controller = controller,
            selectedPackage = selectedNoteApp?.packageName.orEmpty(),
            onSelect = { app ->
                selectedNoteApp = app
                showNoteAppPicker = false
            },
            onDismiss = { showNoteAppPicker = false }
        )
    }

    pendingDeleteNotePkg?.let { pkgToDelete ->
        val displayTitle = appLabelMap[pkgToDelete] ?: pkgToDelete
        AlertDialog(
            onDismissRequest = { pendingDeleteNotePkg = null },
            containerColor = colors.surface,
            title = { Text("Delete app notes?", color = colors.onSurface, fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    text = "Remove all saved instructions for $displayTitle ($pkgToDelete)?",
                    color = colors.onSurfaceVariant,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        controller.removeAppNotes(pkgToDelete)
                        pendingDeleteNotePkg = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = colors.error)
                ) {
                    Text("Delete", color = colors.onError, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteNotePkg = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("Settings", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = colors.primary)

        // 1. Model & BYOK Keys + Check Connection
        Card(
            colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "AI Model & API Keys (Encrypted in AndroidKeyStore)",
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ProviderVendor.entries.forEach { vendor ->
                        FilterChip(
                            selected = cfg.providerVendor == vendor,
                            onClick = {
                                if (cfg.providerVendor != vendor) {
                                    providerTestResult = null
                                    controller.updateConfig {
                                        it.copy(providerVendor = vendor, model = vendor.defaultModel)
                                    }
                                }
                            },
                            label = { Text(vendor.displayName, fontSize = 12.sp) }
                        )
                    }
                }

                if (cfg.providerVendor != ProviderVendor.DEMO) {
                    OutlinedTextField(
                        value = modelInput,
                        onValueChange = { value ->
                            modelInput = value
                            val trimmed = value.trim()
                            if (trimmed.isNotEmpty()) {
                                controller.updateConfig { it.copy(model = trimmed) }
                            }
                        },
                        label = { Text("Model ID") },
                        placeholder = { Text(cfg.providerVendor.defaultModel) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    if (cfg.providerVendor == ProviderVendor.OLLAMA) {
                        val quickModels = remember(discoveredOllamaModels) {
                            (discoveredOllamaModels + listOf("qwen3.5:4b", "qwen2.5vl:7b", "qwen3-vl:8b")).distinct()
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            quickModels.forEach { preset ->
                                FilterChip(
                                    selected = modelInput.trim().equals(preset, ignoreCase = true),
                                    onClick = {
                                        modelInput = preset
                                        controller.updateConfig { it.copy(model = preset) }
                                    },
                                    label = { Text(preset, fontSize = 11.sp) }
                                )
                            }
                        }
                    }

                    if (cfg.providerVendor == ProviderVendor.OLLAMA || cfg.providerVendor == ProviderVendor.OPENAI_COMPATIBLE) {
                        OutlinedTextField(
                            value = baseUrlInput,
                            onValueChange = { value ->
                                baseUrlInput = value
                                val trimmed = value.trim()
                                controller.updateConfig { cur ->
                                    when (cfg.providerVendor) {
                                        ProviderVendor.OLLAMA -> cur.copy(ollamaBaseUrl = trimmed)
                                        ProviderVendor.OPENAI_COMPATIBLE -> cur.copy(customBaseUrl = trimmed)
                                        else -> cur
                                    }
                                }
                            },
                            label = { Text("Server Base URL (e.g. http://192.168.x.x:11434/v1)") },
                            supportingText = {
                                Text(
                                    "Use http://127.0.0.1:11434/v1 for Termux or USB (adb reverse tcp:11434 tcp:11434), or your PC's Wi-Fi IP like http://192.168.1.5:11434/v1 (start Ollama with OLLAMA_HOST=0.0.0.0).",
                                    fontSize = 11.sp
                                )
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    val hasSaved = cfg.providerVendor in uiState.savedKeyVendors
                    OutlinedTextField(
                        value = apiKeyInput,
                        onValueChange = { apiKeyInput = it },
                        label = {
                            Text(
                                when {
                                    hasSaved -> "API Key saved (paste new key to replace)"
                                    cfg.providerVendor.requiresKey -> "Paste ${cfg.providerVendor.displayName} API Key"
                                    else -> "Optional Bearer Key"
                                }
                            )
                        },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                val savedModel = modelInput.trim().ifBlank { cfg.providerVendor.defaultModel }
                                val savedUrl = baseUrlInput.trim().ifBlank { cfg.providerVendor.defaultBaseUrl }
                                modelInput = savedModel
                                baseUrlInput = savedUrl
                                controller.updateConfig { cur ->
                                    val updatedBase = when (cfg.providerVendor) {
                                        ProviderVendor.OLLAMA -> cur.copy(ollamaBaseUrl = savedUrl)
                                        ProviderVendor.OPENAI_COMPATIBLE -> cur.copy(customBaseUrl = savedUrl)
                                        else -> cur
                                    }
                                    updatedBase.copy(model = savedModel)
                                }
                                if (apiKeyInput.isNotBlank()) {
                                    controller.saveApiKey(cfg.providerVendor, apiKeyInput)
                                    apiKeyInput = ""
                                }
                                providerTestResult = true to "Saved ${cfg.providerVendor.id}:$savedModel"
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = colors.primary)
                        ) {
                            Text("Save Model & Key", color = colors.onPrimary, fontWeight = FontWeight.Bold)
                        }

                        OutlinedButton(
                            onClick = {
                                val trimmedModel = modelInput.trim().ifBlank { cfg.providerVendor.defaultModel }
                                val trimmedUrl = baseUrlInput.trim().ifBlank { cfg.providerVendor.defaultBaseUrl }
                                modelInput = trimmedModel
                                baseUrlInput = trimmedUrl
                                val candidate = cfg.let { cur ->
                                    val withUrl = when (cur.providerVendor) {
                                        ProviderVendor.OLLAMA -> cur.copy(ollamaBaseUrl = trimmedUrl)
                                        ProviderVendor.OPENAI_COMPATIBLE -> cur.copy(customBaseUrl = trimmedUrl)
                                        else -> cur
                                    }
                                    withUrl.copy(model = trimmedModel)
                                }
                                // Persist edits immediately before testing
                                controller.updateConfig { candidate }
                                val trimmedKey = apiKeyInput.trim()
                                isTestingProvider = true
                                providerTestResult = null
                                scope.launch {
                                    val result = controller.testProviderConnection(
                                        config = candidate,
                                        apiKeyOverride = trimmedKey.ifBlank { null }
                                    )
                                    if (result.isSuccess && candidate.providerVendor == ProviderVendor.OLLAMA) {
                                        controller.fetchAvailableModels(
                                            config = candidate,
                                            apiKeyOverride = trimmedKey.ifBlank { null }
                                        ).onSuccess { models ->
                                            if (models.isNotEmpty()) discoveredOllamaModels = models
                                        }
                                    }
                                    isTestingProvider = false
                                    providerTestResult = result.fold(
                                        onSuccess = { msg -> true to (msg.ifBlank { "Connection verified" }) },
                                        onFailure = { err -> false to (err.message?.take(280) ?: "Connection failed") }
                                    )
                                }
                            },
                            enabled = !isTestingProvider
                        ) {
                            if (isTestingProvider) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp
                                )
                                Spacer(Modifier.width(6.dp))
                                Text("Checking…", fontSize = 12.sp)
                            } else {
                                Text("Check Connection", fontSize = 12.sp)
                            }
                        }

                        if (hasSaved) {
                            OutlinedButton(onClick = { controller.saveApiKey(cfg.providerVendor, "") }) {
                                Text("Remove Key", fontSize = 12.sp)
                            }
                        }
                    }

                    providerTestResult?.let { (ok, msg) ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (ok) colors.tertiary.copy(alpha = 0.16f) else colors.errorContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = if (ok) Icons.Default.CheckCircle else Icons.Default.ErrorOutline,
                                    contentDescription = null,
                                    tint = if (ok) colors.tertiary else colors.error,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = msg,
                                    fontSize = 12.sp,
                                    color = if (ok) colors.onSurface else colors.onErrorContainer
                                )
                            }
                        }
                    }
                }
            }
        }

        // 2. Safety & Privacy + Installed App Picker for Private Mode
        Card(
            colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant),
            border = if (highlightSafetySection) BorderStroke(1.5.dp, colors.primary) else null,
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Safety & Privacy", fontWeight = FontWeight.SemiBold, color = colors.onSurface)

                SettingToggleRow(
                    title = "Confirm sends, chat Enter, deletes & calls",
                    subtitle = "WhatsApp/chat sends & Enter, calls, bookings, deletes ask first; passwords, payments/UPI & uninstall ALWAYS ask",
                    checked = cfg.confirmationsEnabled,
                    onCheckedChange = { v -> controller.updateConfig { it.copy(confirmationsEnabled = v) } }
                )
                SettingToggleRow(
                    title = "Ask approval before final step",
                    subtitle = "Prompt before tapping a final result, video, or committing action on follow-up turns",
                    checked = cfg.confirmFinalStep,
                    onCheckedChange = { v -> controller.updateConfig { it.copy(confirmFinalStep = v) } }
                )
                SettingToggleRow(
                    title = "Allow Touch Mode (full gesture control)",
                    subtitle = "Opt-in required to dispatch arbitrary screen gestures",
                    checked = cfg.touchModeAllowed,
                    onCheckedChange = { v -> controller.updateConfig { it.copy(touchModeAllowed = v) } }
                )
                SettingToggleRow(
                    title = "Protect password managers",
                    subtitle = "Auto-pause when 1Password, Bitwarden, KeePass, etc. are open",
                    checked = cfg.hidePasswordManagers,
                    onCheckedChange = { v -> controller.updateConfig { it.copy(hidePasswordManagers = v) } }
                )

                // Private Mode App Lock via searchable Installed App Picker
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = colors.surface,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Private Mode: Lock to one app",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.onSurface
                        )
                        if (cfg.privateAppPackage.isBlank()) {
                            Text(
                                text = "Whole Screen (not locked to a single app)",
                                fontSize = 12.sp,
                                color = colors.onSurfaceVariant
                            )
                        } else {
                            val lockedLabel = appLabelMap[cfg.privateAppPackage] ?: cfg.privateAppPackage
                            Text(
                                text = lockedLabel,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.primary
                            )
                            Text(
                                text = cfg.privateAppPackage,
                                fontSize = 11.sp,
                                color = colors.onSurfaceVariant
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { showPrivateAppPicker = true }) {
                                Icon(
                                    imageVector = Icons.Default.Apps,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.settings_pick_app), fontSize = 12.sp)
                            }
                            if (cfg.privateAppPackage.isNotBlank()) {
                                TextButton(onClick = {
                                    controller.updateConfig { it.copy(privateAppPackage = "") }
                                }) {
                                    Text(stringResource(R.string.settings_clear_app_lock), color = colors.error, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3. Voice & TTS Settings (P1.2)
        Card(
            colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Voice & Speech", fontWeight = FontWeight.SemiBold, color = colors.onSurface)

                SettingToggleRow(
                    title = "Speak replies out loud (on-device TTS)",
                    subtitle = "Queues utterances in order; stops immediately when you speak or hit Stop",
                    checked = cfg.speakReplies,
                    onCheckedChange = { v -> controller.updateConfig { it.copy(speakReplies = v) } }
                )

                // Speech rate slider (0.6x - 1.8x)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.settings_voice_rate),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.onSurface
                        )
                        Text(
                            text = String.format(Locale.US, "%.1fx", cfg.ttsSpeechRate.coerceIn(0.6f, 1.8f)),
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            color = colors.primary
                        )
                    }
                    Slider(
                        value = cfg.ttsSpeechRate.coerceIn(0.6f, 1.8f),
                        onValueChange = { rate ->
                            val snapped = (rate * 10f).toInt() / 10f
                            controller.updateConfig { it.copy(ttsSpeechRate = snapped.coerceIn(0.6f, 1.8f)) }
                        },
                        valueRange = 0.6f..1.8f,
                        steps = 11
                    )
                }

                // Installed local voice dropdown
                val defaultVoiceLabel = stringResource(R.string.settings_voice_default)
                val voicePickerPrefix = stringResource(R.string.settings_voice_picker)
                Box(modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = {
                            availableVoices = controller.availableLocalVoices()
                            voiceDropdownExpanded = true
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "$voicePickerPrefix: ${cfg.ttsVoiceName.ifBlank { defaultVoiceLabel }}",
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                        }
                    }

                    DropdownMenu(
                        expanded = voiceDropdownExpanded,
                        onDismissRequest = { voiceDropdownExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text(defaultVoiceLabel) },
                            onClick = {
                                controller.updateConfig { it.copy(ttsVoiceName = "") }
                                voiceDropdownExpanded = false
                            }
                        )
                        availableVoices.forEach { voiceName ->
                            DropdownMenuItem(
                                text = { Text(voiceName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                onClick = {
                                    controller.updateConfig { it.copy(ttsVoiceName = voiceName) }
                                    voiceDropdownExpanded = false
                                }
                            )
                        }
                    }
                }

                OutlinedButton(onClick = { controller.speakTestReply() }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.settings_voice_test), fontSize = 12.sp)
                }

                SettingToggleRow(
                    title = stringResource(R.string.settings_auto_listen_ask),
                    subtitle = "Automatically open the mic after SkyTap finishes asking a follow-up question",
                    checked = cfg.autoListenOnAsk,
                    onCheckedChange = { v -> controller.updateConfig { it.copy(autoListenOnAsk = v) } }
                )

                OutlinedTextField(
                    value = sttLangInput,
                    onValueChange = { sttLangInput = it },
                    label = { Text("Voice language code (blank = auto, e.g. en-IN, hi-IN, es)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedButton(onClick = {
                    controller.updateConfig { it.copy(sttLanguage = sttLangInput.trim()) }
                }) {
                    Text("Save Language")
                }
            }
        }

        // 4. Companion & Pace (P0.5 & P2.2)
        Card(
            colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Companion & Pace", fontWeight = FontWeight.SemiBold, color = colors.onSurface)

                ChipSelectorRow(
                    label = stringResource(R.string.settings_confirm_timeout),
                    options = listOf(5 to "5s", 10 to "10s", 15 to "15s", 30 to "30s"),
                    selected = cfg.confirmTimeoutSec,
                    onSelect = { sec -> controller.updateConfig { it.copy(confirmTimeoutSec = sec) } }
                )

                ChipSelectorRow(
                    label = stringResource(R.string.settings_animation_speed),
                    options = listOf(
                        "slow" to stringResource(R.string.settings_speed_slow),
                        "normal" to stringResource(R.string.settings_speed_normal),
                        "fast" to stringResource(R.string.settings_speed_fast)
                    ),
                    selected = cfg.animationSpeed.lowercase(Locale.ROOT),
                    onSelect = { speed -> controller.updateConfig { it.copy(animationSpeed = speed) } }
                )

                ChipSelectorRow(
                    label = stringResource(R.string.settings_pace_title),
                    options = listOf(
                        "careful" to stringResource(R.string.settings_pace_careful),
                        "normal" to stringResource(R.string.settings_pace_normal),
                        "fast" to stringResource(R.string.settings_pace_fast)
                    ),
                    selected = cfg.actionPace.lowercase(Locale.ROOT),
                    onSelect = { pace -> controller.updateConfig { it.copy(actionPace = pace) } }
                )

                ChipSelectorRow(
                    label = stringResource(R.string.settings_orb_size),
                    options = listOf(
                        "compact" to stringResource(R.string.settings_orb_compact),
                        "normal" to stringResource(R.string.settings_orb_normal),
                        "large" to stringResource(R.string.settings_orb_large)
                    ),
                    selected = cfg.orbSize.lowercase(Locale.ROOT),
                    onSelect = { size -> controller.updateConfig { it.copy(orbSize = size) } }
                )

                SettingToggleRow(
                    title = "Run until task is achieved",
                    subtitle = "No fixed 8-turn cutoff — keeps trying different ways until done (tap STOP or Vol Up+Down anytime)",
                    checked = cfg.runUntilDone,
                    onCheckedChange = { v -> controller.updateConfig { it.copy(runUntilDone = v) } }
                )

                if (!cfg.runUntilDone) {
                    ChipSelectorRow(
                        label = "Max turns per task",
                        options = listOf(8 to "8", 12 to "12", 20 to "20"),
                        selected = cfg.maxTurns,
                        onSelect = { limit -> controller.updateConfig { it.copy(maxTurns = limit) } }
                    )
                }

                SettingToggleRow(
                    title = stringResource(R.string.settings_show_guide_drawings),
                    subtitle = "Render circles, step badges, arrows, and callout highlights over apps",
                    checked = cfg.showGuideDrawings,
                    onCheckedChange = { v -> controller.updateConfig { it.copy(showGuideDrawings = v) } }
                )
            }
        }

        // 5. Per-App Notes with Installed App Picker + Delete Confirmation (P1.3)
        Card(
            colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Per-App Notes (sent only when that app is open)",
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f).padding(end = 8.dp)) {
                        val chosen = selectedNoteApp
                        Text(
                            text = chosen?.label ?: "No app selected",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (chosen != null) colors.primary else colors.onSurfaceVariant
                        )
                        if (chosen != null) {
                            Text(
                                text = chosen.packageName,
                                fontSize = 11.sp,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }
                    OutlinedButton(onClick = { showNoteAppPicker = true }) {
                        Icon(
                            imageVector = Icons.Default.Apps,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.settings_pick_app), fontSize = 12.sp)
                    }
                }

                OutlinedTextField(
                    value = noteTextInput,
                    onValueChange = { noteTextInput = it },
                    label = { Text("Instruction (e.g. Sign emails with 'Best, Sam')") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedButton(
                    onClick = {
                        val pkg = selectedNoteApp?.packageName.orEmpty()
                        if (pkg.isNotBlank() && noteTextInput.isNotBlank()) {
                            controller.addAppNote(pkg, noteTextInput)
                            noteTextInput = ""
                        }
                    },
                    enabled = selectedNoteApp != null && noteTextInput.isNotBlank()
                ) {
                    Text("Add App Note")
                }

                cfg.appNotes.forEach { (pkg, notes) ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = colors.surface,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = appLabelMap[pkg] ?: pkg,
                                    color = colors.primary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                if (appLabelMap[pkg] != null) {
                                    Text(
                                        text = pkg,
                                        color = colors.onSurfaceVariant,
                                        fontSize = 10.sp
                                    )
                                }
                                notes.forEach { n ->
                                    Text("• $n", color = colors.onSurface, fontSize = 12.sp)
                                }
                            }
                            TextButton(onClick = { pendingDeleteNotePkg = pkg }) {
                                Text("Remove", color = colors.error, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }

        // 6. Appearance & Diagnostics (P2.3)
        Card(
            colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "${stringResource(R.string.settings_theme_title)} & Diagnostics",
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface
                )

                ChipSelectorRow(
                    label = stringResource(R.string.settings_theme_title),
                    options = listOf(
                        "system" to stringResource(R.string.settings_theme_system),
                        "dark" to stringResource(R.string.settings_theme_dark),
                        "light" to stringResource(R.string.settings_theme_light)
                    ),
                    selected = cfg.themeMode.lowercase(Locale.ROOT),
                    onSelect = { theme -> controller.updateConfig { it.copy(themeMode = theme) } }
                )

                OutlinedButton(
                    onClick = { controller.resetOnboarding() },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.settings_rerun_onboarding))
                }

                OutlinedButton(
                    onClick = {
                        val report = controller.buildRedactedDiagnosticReport()
                        copyToClipboard(context, "SkyTap Diagnostic Report", report)
                        diagnosticCopied = true
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = if (diagnosticCopied) Icons.Default.Check else Icons.Default.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (diagnosticCopied) "Copied redacted diagnostic report" else stringResource(R.string.settings_copy_diagnostics)
                    )
                }

                OutlinedButton(
                    onClick = { controller.clearSessionHistory() },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Clear session memory (${uiState.sessionHistoryCount})")
                }
            }
        }

        // 7. System Permissions Checklist
        Card(
            colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("System Permissions", fontWeight = FontWeight.SemiBold, color = colors.onSurface)
                PermissionRow(
                    title = "Accessibility Service",
                    detail = "Read UI tree & perform actions",
                    granted = uiState.readiness.accessibilityEnabled,
                    onGrant = onOpenAccessibilitySettings
                )
                PermissionRow(
                    title = "Overlay Permission",
                    detail = "Floating companion & confirmation pill",
                    granted = uiState.readiness.overlayPermissionGranted,
                    onGrant = onOpenOverlaySettings
                )
                PermissionRow(
                    title = "Microphone",
                    detail = "Push-to-talk voice input",
                    granted = uiState.readiness.microphoneGranted,
                    onGrant = onRequestMicPermission
                )
                PermissionRow(
                    title = "Screen Vision",
                    detail = "Masked screenshots for visual accuracy",
                    granted = uiState.readiness.screenCaptureActive,
                    onGrant = { onToggleScreenCapture(true) }
                )
            }
        }
    }
}

@Composable
private fun <T> ChipSelectorRow(
    label: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = colors.onSurface)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            options.forEach { (value, title) ->
                FilterChip(
                    selected = selected == value,
                    onClick = { onSelect(value) },
                    label = { Text(title, fontSize = 12.sp) }
                )
            }
        }
    }
}

private data class TaskRunGroup(
    val id: String,
    val startedAtMs: Long,
    val steps: List<RunStepLog>,
    val totalTiming: ActionTiming,
    val summaryCommand: String,
    val containsRedactedInput: Boolean
)

@Composable
private fun HistoryTab(
    steps: List<RunStepLog>,
    onClear: () -> Unit,
    onReplayInDryRun: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var searchQuery by remember { mutableStateOf("") }

    val groupedByDay = remember(steps, searchQuery) {
        val runs = groupStepsIntoTaskRuns(steps)
        val q = searchQuery.trim()
        val filteredRuns = if (q.isEmpty()) {
            runs
        } else {
            runs.filter { run ->
                run.steps.any { s ->
                    s.redactedCommand.contains(q, ignoreCase = true) ||
                        s.message.contains(q, ignoreCase = true) ||
                        s.verdict.contains(q, ignoreCase = true) ||
                        s.source.contains(q, ignoreCase = true)
                }
            }
        }
        bucketRunsByDay(filteredRuns)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("Local Run History", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = colors.primary)
                Text(
                    text = "Stored on-device only (JSONL); typed text is redacted",
                    fontSize = 12.sp,
                    color = colors.onSurfaceVariant
                )
            }
            if (steps.isNotEmpty()) {
                TextButton(onClick = onClear) {
                    Text("Clear", color = colors.error)
                }
            }
        }

        // Search bar filtering by app package, command summary, or outcome
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("Search runs by app, command, or outcome…") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = if (searchQuery.isNotEmpty()) {
                {
                    IconButton(onClick = { searchQuery = "" }) {
                        Icon(Icons.Default.Close, contentDescription = "Clear search")
                    }
                }
            } else null,
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        // 6-Clock Legend
        SixClockLegendRow()

        if (steps.isEmpty()) {
            Text("No recorded runs yet.", color = colors.onSurfaceVariant, fontSize = 14.sp)
        } else if (groupedByDay.isEmpty()) {
            Text("No runs match \"$searchQuery\".", color = colors.onSurfaceVariant, fontSize = 14.sp)
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                groupedByDay.forEach { (bucketLabel, runs) ->
                    item(key = "header_$bucketLabel") {
                        Text(
                            text = bucketLabel,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = colors.primary,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    items(runs, key = { it.id }) { run ->
                        TaskRunGroupCard(
                            run = run,
                            onReplayInDryRun = onReplayInDryRun
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskRunGroupCard(
    run: TaskRunGroup,
    onReplayInDryRun: (String) -> Unit
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var copiedFeedback by remember(run.id) { mutableStateOf(false) }

    LaunchedEffect(copiedFeedback) {
        if (copiedFeedback) {
            delay(1_500L)
            copiedFeedback = false
        }
    }

    val timeLabel = remember(run.startedAtMs) {
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(run.startedAtMs))
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = run.summaryCommand,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "$timeLabel  •  ${run.steps.size} step${if (run.steps.size == 1) "" else "s"}  •  ${run.totalTiming.totalMs}ms",
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariant
                    )
                }
            }

            // Aggregated proportional 6-Clock stacked bar for the run
            SixClockLatencyBar(timing = run.totalTiming)

            // Steps inside this task run
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                run.steps.forEach { step ->
                    StepLogCard(step = step, showClockBar = run.steps.size > 1)
                }
            }

            // Actions: Copy log (redacted) & Replay in Dry-run
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = {
                        copyToClipboard(context, "SkyTap run log", formatRedactedRunLog(run))
                        copiedFeedback = true
                    }
                ) {
                    Icon(
                        imageVector = if (copiedFeedback) Icons.Default.Check else Icons.Default.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(if (copiedFeedback) "Copied" else "Copy log", fontSize = 12.sp)
                }

                OutlinedButton(
                    onClick = { onReplayInDryRun(run.summaryCommand) },
                    enabled = !run.containsRedactedInput && run.summaryCommand.isNotBlank()
                ) {
                    Icon(
                        imageVector = Icons.Default.Replay,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = if (run.containsRedactedInput) "Replay disabled (redacted)" else "Replay in Dry-run",
                        fontSize = 12.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun SixClockLegendRow() {
    val colors = MaterialTheme.colorScheme
    val entries = listOf(
        "Obs" to CLOCK_OBS_COLOR,
        "Net" to CLOCK_NET_COLOR,
        "LLM" to CLOCK_LLM_COLOR,
        "Gate" to CLOCK_GATE_COLOR,
        "Act" to CLOCK_ACT_COLOR
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        entries.forEach { (name, tint) ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(tint)
                )
                Text(name, fontSize = 11.sp, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun SixClockLatencyBar(timing: ActionTiming) {
    val colors = MaterialTheme.colorScheme
    val segments = listOf(
        timing.observationMs.coerceAtLeast(0L) to CLOCK_OBS_COLOR,
        timing.networkMs.coerceAtLeast(0L) to CLOCK_NET_COLOR,
        timing.inferenceMs.coerceAtLeast(0L) to CLOCK_LLM_COLOR,
        timing.gateMs.coerceAtLeast(0L) to CLOCK_GATE_COLOR,
        timing.dispatchMs.coerceAtLeast(0L) to CLOCK_ACT_COLOR
    )
    val sum = segments.sumOf { it.first }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(8.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(colors.outlineVariant.copy(alpha = 0.45f))
    ) {
        if (sum > 0L) {
            segments.forEach { (ms, tint) ->
                if (ms > 0L) {
                    Box(
                        modifier = Modifier
                            .weight(ms.toFloat())
                            .fillMaxHeight()
                            .background(tint)
                    )
                }
            }
        }
    }
}

@Composable
private fun StepLogCard(
    step: RunStepLog,
    showClockBar: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val warnAccent = amberAccentColor()
    val verdictColor = when {
        step.verdict.startsWith("allow") || step.verdict == "confirmed" -> colors.tertiary
        step.verdict.startsWith("would-ask") -> warnAccent
        else -> colors.error
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = colors.surface),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    text = step.redactedCommand,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                )
                Text(
                    text = step.verdict,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = verdictColor
                )
            }
            Text(step.message, fontSize = 12.sp, color = colors.onSurfaceVariant)
            if (showClockBar) {
                SixClockLatencyBar(timing = step.timing)
            }
            val t = step.timing
            Text(
                text = "Turn ${step.turn} • ${step.source} • total=${t.totalMs}ms (obs=${t.observationMs} net=${t.networkMs} llm=${t.inferenceMs} gate=${t.gateMs} act=${t.dispatchMs})",
                fontSize = 10.sp,
                color = colors.onSurfaceVariant,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = colors.onSurface, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = colors.onSurfaceVariant, fontSize = 12.sp)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

private fun currentUptimeMillis(): Long = try {
    SystemClock.uptimeMillis()
} catch (_: Throwable) {
    System.currentTimeMillis()
}

private fun formatElapsedDuration(totalSeconds: Long): String {
    val mins = totalSeconds / 60L
    val secs = totalSeconds % 60L
    return String.format(Locale.US, "%d:%02d", mins, secs)
}

private fun stripMarkdownSafely(raw: String): String {
    val noLinks = MD_LINK_REGEX.replace(raw, "$1")
    val noRawUrls = RAW_URL_REGEX.replace(noLinks, "[link removed]")
    val noHeadings = MD_HEADING_REGEX.replace(noRawUrls, "")
    val noInline = MD_INLINE_REGEX.replace(noHeadings, "")
    return noInline.trim()
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    runCatching {
        val mgr = context.getSystemService(ClipboardManager::class.java)
        mgr?.setPrimaryClip(ClipData.newPlainText(label, text))
    }
}

private fun isRedactedCommand(command: String): Boolean {
    val lower = command.lowercase(Locale.ROOT)
    return lower.contains("[typed") || lower.contains("[redacted")
}

private fun groupStepsIntoTaskRuns(steps: List<RunStepLog>): List<TaskRunGroup> {
    if (steps.isEmpty()) return emptyList()
    val chronological = steps.sortedBy { it.timestampMs }
    val groups = mutableListOf<MutableList<RunStepLog>>()

    chronological.forEach { step ->
        val current = groups.lastOrNull()
        val startNew = current == null ||
            step.turn < current.last().turn ||
            (step.timestampMs - current.last().timestampMs) > 10_000L
        if (startNew) {
            groups += mutableListOf(step)
        } else {
            current.add(step)
        }
    }

    return groups
        .mapIndexed { idx, runSteps ->
            val started = runSteps.first().timestampMs
            val totalTiming = ActionTiming(
                observationMs = runSteps.sumOf { it.timing.observationMs },
                networkMs = runSteps.sumOf { it.timing.networkMs },
                inferenceMs = runSteps.sumOf { it.timing.inferenceMs },
                gateMs = runSteps.sumOf { it.timing.gateMs },
                dispatchMs = runSteps.sumOf { it.timing.dispatchMs },
                totalMs = runSteps.sumOf { it.timing.totalMs }
            )
            val summaryCmd = runSteps.first().redactedCommand
            val redacted = runSteps.any { isRedactedCommand(it.redactedCommand) }
            TaskRunGroup(
                id = "${started}_${idx}_${runSteps.size}",
                startedAtMs = started,
                steps = runSteps,
                totalTiming = totalTiming,
                summaryCommand = summaryCmd,
                containsRedactedInput = redacted
            )
        }
        .reversed()
}

private fun bucketRunsByDay(runs: List<TaskRunGroup>): List<Pair<String, List<TaskRunGroup>>> {
    if (runs.isEmpty()) return emptyList()
    val cal = Calendar.getInstance()
    cal.set(Calendar.HOUR_OF_DAY, 0)
    cal.set(Calendar.MINUTE, 0)
    cal.set(Calendar.SECOND, 0)
    cal.set(Calendar.MILLISECOND, 0)
    val todayStartMs = cal.timeInMillis
    cal.add(Calendar.DAY_OF_YEAR, -1)
    val yesterdayStartMs = cal.timeInMillis

    val today = mutableListOf<TaskRunGroup>()
    val yesterday = mutableListOf<TaskRunGroup>()
    val earlier = mutableListOf<TaskRunGroup>()

    runs.forEach { run ->
        when {
            run.startedAtMs >= todayStartMs -> today += run
            run.startedAtMs >= yesterdayStartMs -> yesterday += run
            else -> earlier += run
        }
    }

    return buildList {
        if (today.isNotEmpty()) add("Today" to today)
        if (yesterday.isNotEmpty()) add("Yesterday" to yesterday)
        if (earlier.isNotEmpty()) add("Earlier" to earlier)
    }
}

private fun formatRedactedRunLog(run: TaskRunGroup): String = buildString {
    val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    appendLine("SkyTap Redacted Run Log (${fmt.format(Date(run.startedAtMs))})")
    run.steps.forEach { step ->
        val t = step.timing
        appendLine(
            "Turn ${step.turn} [${step.verdict}] ${step.redactedCommand} — ${step.message} " +
                "(total=${t.totalMs}ms obs=${t.observationMs} net=${t.networkMs} llm=${t.inferenceMs} gate=${t.gateMs} act=${t.dispatchMs})"
        )
    }
}.trimEnd()
