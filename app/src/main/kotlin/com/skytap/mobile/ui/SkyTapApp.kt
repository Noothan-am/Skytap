package com.skytap.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.skytap.core.model.AgentMode
import com.skytap.core.model.CompanionState
import com.skytap.core.model.ProviderVendor
import com.skytap.core.model.RunStepLog
import com.skytap.mobile.controller.SkyTapController
import com.skytap.mobile.controller.SkyTapUiState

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
    var selectedTab by remember { mutableIntStateOf(0) }

    // In-app confirmation modal mirroring the floating Confirmation Pill
    uiState.pendingConfirmation?.let { pending ->
        AlertDialog(
            onDismissRequest = { pending.resolve(false) },
            title = {
                Text(
                    if (pending.alwaysAsk) "Security Confirmation Required" else "Confirm Action",
                    color = AmberWarn
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(pending.summary, fontWeight = FontWeight.SemiBold, color = Color.White)
                    Text(pending.reason, color = Color(0xFFCBD5E1), fontSize = 13.sp)
                    if (pending.alwaysAsk) {
                        Text(
                            "Credentials, payments, and destructive actions always ask for confirmation.",
                            color = AmberWarn,
                            fontSize = 12.sp
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { pending.resolve(true) },
                    colors = ButtonDefaults.buttonColors(containerColor = SkyCyan)
                ) {
                    Text("Confirm Now", color = Color(0xFF062033), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pending.resolve(false) }) {
                    Text("Cancel", color = Color.White)
                }
            },
            containerColor = CardSlate
        )
    }

    Scaffold(
        containerColor = DeepSlate,
        bottomBar = {
            NavigationBar(containerColor = SurfaceSlate) {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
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
                    onClick = { selectedTab = 2 },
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
                    onOpenAccessibilitySettings = onOpenAccessibilitySettings
                )
                1 -> SettingsTab(
                    controller = controller,
                    uiState = uiState,
                    onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                    onOpenOverlaySettings = onOpenOverlaySettings,
                    onRequestMicPermission = onRequestMicPermission
                )
                else -> HistoryTab(
                    steps = uiState.recentHistory,
                    onClear = { controller.clearHistory() }
                )
            }
        }
    }
}

@Composable
private fun CompanionHomeTab(
    controller: SkyTapController,
    uiState: SkyTapUiState,
    onToggleOverlayService: (Boolean) -> Unit,
    onToggleScreenCapture: (Boolean) -> Unit,
    onOpenAccessibilitySettings: () -> Unit
) {
    var commandText by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header + Live Privacy Status Banner
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("SkyTap", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = SkyCyan)
                val dest = if (uiState.config.providerVendor == ProviderVendor.DEMO) {
                    "Offline Demo (nothing leaves phone)"
                } else {
                    "Screen -> ${uiState.config.providerVendor.displayName} (${uiState.config.model})"
                }
                Text(dest, fontSize = 12.sp, color = Color(0xFF94A3B8))
            }

            if (uiState.isRunning || uiState.isListening) {
                Button(
                    onClick = { controller.emergencyStop() },
                    colors = ButtonDefaults.buttonColors(containerColor = RoseDanger)
                ) {
                    Icon(Icons.Default.Stop, contentDescription = "Stop")
                    Spacer(Modifier.width(4.dp))
                    Text("STOP")
                }
            }
        }

        // Companion State Card
        val badgeColor = when (uiState.companionState) {
            CompanionState.IDLE -> SkyCyan
            CompanionState.LISTENING -> SkyCyan
            CompanionState.THINKING -> Color(0xFF818CF8)
            CompanionState.ACTING -> EmeraldOk
            CompanionState.CONFIRMING -> AmberWarn
            CompanionState.GUIDING -> VioletGuide
            CompanionState.PAUSED -> AmberWarn
            CompanionState.ERROR -> RoseDanger
            CompanionState.DONE -> EmeraldOk
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = CardSlate),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = uiState.companionState.name,
                        color = badgeColor,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                    Text(
                        text = "Kill switch: Vol Up + Down",
                        color = Color(0xFF94A3B8),
                        fontSize = 11.sp
                    )
                }
                Text(
                    text = if (uiState.isListening && uiState.liveTranscript.isNotBlank()) {
                        "\"${uiState.liveTranscript}\""
                    } else {
                        uiState.latestReply.ifBlank { uiState.statusDetail }
                    },
                    color = Color.White,
                    fontSize = 14.sp
                )
            }
        }

        // Quick Toggles: Floating Bubble & Screen Vision
        Card(
            colors = CardDefaults.cardColors(containerColor = CardSlate),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Floating Companion Orb", color = Color.White, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                        Text("Push-to-talk over any app + floating STOP pill", color = Color(0xFF94A3B8), fontSize = 12.sp)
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
                    Column(Modifier.weight(1f)) {
                        Text("Screen Vision (MediaProjection)", color = Color.White, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                        Text("Streams downscaled frames; blacks out password fields", color = Color(0xFF94A3B8), fontSize = 12.sp)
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

        // Mode Switcher
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            AgentMode.entries.forEach { mode ->
                FilterChip(
                    selected = uiState.config.mode == mode,
                    onClick = { controller.updateConfig { it.copy(mode = mode) } },
                    label = { Text(mode.label, fontSize = 13.sp) }
                )
            }
        }

        // Quick Ask Bar + Mic Button
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = commandText,
                onValueChange = { commandText = it },
                placeholder = { Text("Ask SkyTap (e.g. 'scroll down', 'search coffee')...") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = {
                    if (uiState.isListening) controller.voiceManager.stopListening()
                    else controller.startVoiceCommand()
                },
                modifier = Modifier.background(
                    if (uiState.isListening) RoseDanger else CardSlate,
                    RoundedCornerShape(14.dp)
                )
            ) {
                Icon(Icons.Default.Mic, contentDescription = "Push to Talk", tint = Color.White)
            }
            IconButton(
                onClick = {
                    if (commandText.isNotBlank()) {
                        controller.submitCommand(commandText)
                        commandText = ""
                    }
                },
                modifier = Modifier.background(SkyCyan, RoundedCornerShape(14.dp))
            ) {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send", tint = Color(0xFF062033))
            }
        }

        // Instant Demo Chips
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

        // Live Step Feed
        Text("Execution Steps", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFFCBD5E1))
        if (uiState.currentRunSteps.isEmpty()) {
            Text(
                "No steps yet. Tap a quick chip above or press the mic to talk.",
                fontSize = 13.sp,
                color = Color(0xFF64748B)
            )
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(uiState.currentRunSteps) { step ->
                    StepLogCard(step)
                }
            }
        }
    }
}

@Composable
private fun SettingsTab(
    controller: SkyTapController,
    uiState: SkyTapUiState,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onRequestMicPermission: () -> Unit
) {
    val cfg = uiState.config
    var modelInput by remember(cfg.providerVendor, cfg.model) { mutableStateOf(cfg.model) }
    var apiKeyInput by remember(cfg.providerVendor) { mutableStateOf("") }
    var baseUrlInput by remember(cfg.providerVendor) { mutableStateOf(cfg.baseUrlFor(cfg.providerVendor)) }
    var privatePkgInput by remember(cfg.privateAppPackage) { mutableStateOf(cfg.privateAppPackage) }
    var sttLangInput by remember(cfg.sttLanguage) { mutableStateOf(cfg.sttLanguage) }
    var notePkgInput by remember { mutableStateOf("") }
    var noteTextInput by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("Settings", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = SkyCyan)

        // Model & BYOK Keys
        Card(
            colors = CardDefaults.cardColors(containerColor = CardSlate),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("AI Model & API Keys (Encrypted in AndroidKeyStore)", fontWeight = FontWeight.SemiBold, color = Color.White)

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
                                controller.updateConfig {
                                    it.copy(providerVendor = vendor, model = vendor.defaultModel)
                                }
                            },
                            label = { Text(vendor.displayName, fontSize = 12.sp) }
                        )
                    }
                }

                if (cfg.providerVendor != ProviderVendor.DEMO) {
                    OutlinedTextField(
                        value = modelInput,
                        onValueChange = { modelInput = it },
                        label = { Text("Model ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    if (cfg.providerVendor == ProviderVendor.OLLAMA || cfg.providerVendor == ProviderVendor.OPENAI_COMPATIBLE) {
                        OutlinedTextField(
                            value = baseUrlInput,
                            onValueChange = { baseUrlInput = it },
                            label = { Text("Server Base URL (HTTPS or http://127.0.0.1:11434/v1)") },
                            supportingText = {
                                Text(
                                    "Cleartext HTTP is restricted to 127.0.0.1/localhost (e.g. adb reverse tcp:11434 tcp:11434). Use HTTPS for LAN servers.",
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
                                if (hasSaved) "API Key saved (paste new key to replace)"
                                else if (cfg.providerVendor.requiresKey) "Paste ${cfg.providerVendor.displayName} API Key"
                                else "Optional Bearer Key"
                            )
                        },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                controller.updateConfig { cur ->
                                    val updatedBase = when (cfg.providerVendor) {
                                        ProviderVendor.OLLAMA -> cur.copy(ollamaBaseUrl = baseUrlInput.trim())
                                        ProviderVendor.OPENAI_COMPATIBLE -> cur.copy(customBaseUrl = baseUrlInput.trim())
                                        else -> cur
                                    }
                                    updatedBase.copy(model = modelInput.trim().ifBlank { cfg.providerVendor.defaultModel })
                                }
                                if (apiKeyInput.isNotBlank()) {
                                    controller.saveApiKey(cfg.providerVendor, apiKeyInput)
                                    apiKeyInput = ""
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = SkyCyan)
                        ) {
                            Text("Save Model & Key", color = Color(0xFF062033), fontWeight = FontWeight.Bold)
                        }
                        if (hasSaved) {
                            OutlinedButton(onClick = { controller.saveApiKey(cfg.providerVendor, "") }) {
                                Text("Remove Key")
                            }
                        }
                    }
                }
            }
        }

        // Safety & Privacy
        Card(
            colors = CardDefaults.cardColors(containerColor = CardSlate),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Safety & Privacy", fontWeight = FontWeight.SemiBold, color = Color.White)

                SettingToggleRow(
                    title = "Confirm sends, deletes & calls",
                    subtitle = "Passwords, logins, payments/UPI & uninstall ALWAYS ask even if off",
                    checked = cfg.confirmationsEnabled,
                    onCheckedChange = { v -> controller.updateConfig { it.copy(confirmationsEnabled = v) } }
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

                OutlinedTextField(
                    value = privatePkgInput,
                    onValueChange = { privatePkgInput = it },
                    label = { Text("Private Mode: Lock to one app package (optional)") },
                    placeholder = { Text("e.g. com.android.chrome") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedButton(onClick = {
                    controller.updateConfig { it.copy(privateAppPackage = privatePkgInput.trim()) }
                }) {
                    Text("Save Private App Lock")
                }
            }
        }

        // Voice Settings
        Card(
            colors = CardDefaults.cardColors(containerColor = CardSlate),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Voice & Speech", fontWeight = FontWeight.SemiBold, color = Color.White)
                SettingToggleRow(
                    title = "Speak replies out loud (on-device TTS)",
                    subtitle = "Off by default; stops immediately when you speak or hit Stop",
                    checked = cfg.speakReplies,
                    onCheckedChange = { v -> controller.updateConfig { it.copy(speakReplies = v) } }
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

        // Per-App Notes
        Card(
            colors = CardDefaults.cardColors(containerColor = CardSlate),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Per-App Notes (sent only when that app is open)", fontWeight = FontWeight.SemiBold, color = Color.White)
                OutlinedTextField(
                    value = notePkgInput,
                    onValueChange = { notePkgInput = it },
                    label = { Text("App package (e.g. com.google.android.gm)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = noteTextInput,
                    onValueChange = { noteTextInput = it },
                    label = { Text("Instruction (e.g. Sign emails with 'Best, Sam')") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedButton(onClick = {
                    controller.addAppNote(notePkgInput, noteTextInput)
                    noteTextInput = ""
                }) {
                    Text("Add App Note")
                }
                cfg.appNotes.forEach { (pkg, notes) ->
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(pkg, color = SkyCyan, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            notes.forEach { n -> Text("• $n", color = Color(0xFFCBD5E1), fontSize = 12.sp) }
                        }
                        TextButton(onClick = { controller.removeAppNotes(pkg) }) {
                            Text("Remove", color = RoseDanger)
                        }
                    }
                }
            }
        }

        // Permissions Checklist
        Card(
            colors = CardDefaults.cardColors(containerColor = CardSlate),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("System Permissions", fontWeight = FontWeight.SemiBold, color = Color.White)
                PermissionRow("Accessibility Service", "Read UI tree & perform actions", uiState.readiness.accessibilityEnabled, onOpenAccessibilitySettings)
                PermissionRow("Overlay Permission", "Floating companion & confirmation pill", uiState.readiness.overlayPermissionGranted, onOpenOverlaySettings)
                PermissionRow("Microphone", "Push-to-talk voice input", uiState.readiness.microphoneGranted, onRequestMicPermission)
            }
        }
    }
}

@Composable
private fun HistoryTab(
    steps: List<RunStepLog>,
    onClear: () -> Unit
) {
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
            Column {
                Text("Local Run History", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = SkyCyan)
                Text("Stored on-device only (JSONL); typed text is redacted", fontSize = 12.sp, color = Color(0xFF94A3B8))
            }
            if (steps.isNotEmpty()) {
                TextButton(onClick = onClear) {
                    Text("Clear", color = RoseDanger)
                }
            }
        }

        if (steps.isEmpty()) {
            Text("No recorded runs yet.", color = Color(0xFF64748B), fontSize = 14.sp)
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(steps) { step ->
                    StepLogCard(step)
                }
            }
        }
    }
}

@Composable
private fun StepLogCard(step: RunStepLog) {
    val verdictColor = when {
        step.verdict.startsWith("allow") || step.verdict == "confirmed" -> EmeraldOk
        step.verdict.startsWith("would-ask") -> AmberWarn
        else -> RoseDanger
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = SurfaceSlate),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    text = step.redactedCommand,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    color = Color.White,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = step.verdict,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = verdictColor
                )
            }
            Text(step.message, fontSize = 12.sp, color = Color(0xFFCBD5E1))
            val t = step.timing
            Text(
                text = "Turn ${step.turn} • ${step.source} • total=${t.totalMs}ms (obs=${t.observationMs} net=${t.networkMs} llm=${t.inferenceMs} gate=${t.gateMs} act=${t.dispatchMs})",
                fontSize = 10.sp,
                color = Color(0xFF64748B),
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
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = Color(0xFF94A3B8), fontSize = 12.sp)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
