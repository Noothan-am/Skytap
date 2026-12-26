package com.skytap.mobile.ui

import android.animation.ValueAnimator
import android.content.Intent
import android.provider.Settings
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.skytap.core.model.ProviderVendor
import com.skytap.mobile.SkyTapApplication
import com.skytap.mobile.controller.InstalledAppInfo
import com.skytap.mobile.controller.SkyTapController
import com.skytap.mobile.controller.SkyTapUiState
import com.skytap.mobile.overlay.FloatingCompanionService
import com.skytap.mobile.service.ProjectionPermissionActivity
import kotlinx.coroutines.launch

private val ONBOARDING_PROVIDERS = listOf(
    ProviderVendor.DEMO,
    ProviderVendor.GEMINI,
    ProviderVendor.OPENAI,
    ProviderVendor.ANTHROPIC,
    ProviderVendor.OPENROUTER,
    ProviderVendor.OLLAMA
)

@Composable
fun OnboardingScreen(
    uiState: SkyTapUiState,
    onTryDryRunDemo: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onAcceptPrivacyAndFinish: () -> Unit
) {
    val context = LocalContext.current
    val controller = remember(context) {
        (context.applicationContext as? SkyTapApplication)?.controller
    }
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme

    var step by remember { mutableIntStateOf(0) }
    var previewSeed by remember { mutableIntStateOf(0) }

    // Step 2: Provider setup state
    var selectedVendor by remember { mutableStateOf(uiState.config.providerVendor) }
    var modelInput by remember(selectedVendor) {
        mutableStateOf(
            if (selectedVendor == uiState.config.providerVendor && uiState.config.model.isNotBlank()) {
                uiState.config.model
            } else {
                selectedVendor.defaultModel
            }
        )
    }
    var baseUrlInput by remember(selectedVendor) {
        mutableStateOf(uiState.config.baseUrlFor(selectedVendor))
    }
    var apiKeyInput by remember(selectedVendor) { mutableStateOf("") }
    var isTestingConnection by remember { mutableStateOf(false) }
    var connectionResult by remember(selectedVendor) { mutableStateOf<Pair<Boolean, String>?>(null) }

    // Step 3: Private Mode single-app picker state
    var showAppPicker by remember { mutableStateOf(false) }
    var installedApps by remember { mutableStateOf<List<InstalledAppInfo>>(emptyList()) }

    // Step 4: Opt-in Assist mode when ready (keeps DRY_RUN default unless user opts in)
    var startInAssistOptIn by remember { mutableStateOf(false) }

    LaunchedEffect(controller, showAppPicker) {
        if (controller != null && (showAppPicker || uiState.config.privateAppPackage.isNotBlank()) && installedApps.isEmpty()) {
            installedApps = controller.installedLaunchableApps()
        }
    }

    if (showAppPicker && controller != null) {
        InstalledAppPickerDialog(
            title = "Lock SkyTap to One App",
            controller = controller,
            selectedPackage = uiState.config.privateAppPackage,
            onSelect = { app ->
                controller.updateConfig { it.copy(privateAppPackage = app.packageName) }
                showAppPicker = false
            },
            onDismiss = { showAppPicker = false }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Brand Header + 4-step indicator
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "SkyTap",
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.primary
                )
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = colors.surfaceVariant
                ) {
                    Text(
                        text = "Step ${step + 1} of 4",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                    )
                }
            }
            Text(
                text = "Talk, it taps. Private voice & screen agent for Android.",
                fontSize = 14.sp,
                color = colors.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                repeat(4) { index ->
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(4.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(
                                if (index <= step) colors.primary else colors.outlineVariant
                            )
                    )
                }
            }
        }

        when (step) {
            0 -> OnboardingWelcomeStep(
                uiState = uiState,
                previewSeed = previewSeed,
                onReplayPreview = { previewSeed += 1 },
                onTryDryRunDemo = {
                    previewSeed += 1
                    onTryDryRunDemo()
                },
                onNext = { step = 1 }
            )

            1 -> OnboardingModelStep(
                selectedVendor = selectedVendor,
                modelInput = modelInput,
                baseUrlInput = baseUrlInput,
                apiKeyInput = apiKeyInput,
                hasSavedKey = selectedVendor in uiState.savedKeyVendors,
                isTesting = isTestingConnection,
                connectionResult = connectionResult,
                onSelectVendor = { vendor ->
                    if (selectedVendor != vendor) {
                        selectedVendor = vendor
                        connectionResult = null
                        controller?.updateConfig {
                            it.copy(providerVendor = vendor, model = vendor.defaultModel)
                        }
                    }
                },
                onModelChange = { value ->
                    modelInput = value
                    val trimmed = value.trim()
                    if (trimmed.isNotEmpty()) {
                        controller?.updateConfig {
                            it.copy(providerVendor = selectedVendor, model = trimmed)
                        }
                    }
                },
                onBaseUrlChange = { value ->
                    baseUrlInput = value
                    val trimmed = value.trim()
                    controller?.updateConfig { cur ->
                        when (selectedVendor) {
                            ProviderVendor.OLLAMA -> cur.copy(providerVendor = selectedVendor, ollamaBaseUrl = trimmed)
                            ProviderVendor.OPENAI_COMPATIBLE -> cur.copy(providerVendor = selectedVendor, customBaseUrl = trimmed)
                            else -> cur
                        }
                    }
                },
                onApiKeyChange = { apiKeyInput = it },
                onCheckAndSave = {
                    val activeController = controller ?: return@OnboardingModelStep
                    val trimmedModel = modelInput.trim().ifBlank { selectedVendor.defaultModel }
                    val trimmedUrl = baseUrlInput.trim()
                    val candidate = uiState.config.let { cur ->
                        val withUrl = when (selectedVendor) {
                            ProviderVendor.OLLAMA -> cur.copy(ollamaBaseUrl = trimmedUrl.ifBlank { selectedVendor.defaultBaseUrl })
                            ProviderVendor.OPENAI_COMPATIBLE -> cur.copy(customBaseUrl = trimmedUrl.ifBlank { selectedVendor.defaultBaseUrl })
                            else -> cur
                        }
                        withUrl.copy(providerVendor = selectedVendor, model = trimmedModel)
                    }
                    val trimmedKey = apiKeyInput.trim()
                    // Always save the user's chosen model & URL immediately even if the server isn't reachable yet
                    activeController.updateConfig { candidate }
                    if (trimmedKey.isNotEmpty()) {
                        activeController.saveApiKey(selectedVendor, trimmedKey)
                        apiKeyInput = ""
                    }
                    isTestingConnection = true
                    connectionResult = null
                    scope.launch {
                        val result = activeController.testProviderConnection(
                            config = candidate,
                            apiKeyOverride = trimmedKey.ifBlank { null }
                        )
                        isTestingConnection = false
                        result.fold(
                            onSuccess = { msg ->
                                connectionResult = true to (msg.ifBlank { "Connected to ${selectedVendor.displayName}" })
                            },
                            onFailure = { err ->
                                connectionResult = false to (err.message?.take(260) ?: "Connection check failed")
                            }
                        )
                    }
                },
                onUseDemoForNow = {
                    selectedVendor = ProviderVendor.DEMO
                    apiKeyInput = ""
                    connectionResult = null
                    controller?.updateConfig {
                        it.copy(
                            providerVendor = ProviderVendor.DEMO,
                            model = ProviderVendor.DEMO.defaultModel
                        )
                    }
                    step = 2
                },
                onBack = { step = 0 },
                onNext = {
                    if (selectedVendor != ProviderVendor.DEMO) {
                        val trimmedModel = modelInput.trim().ifBlank { selectedVendor.defaultModel }
                        val trimmedUrl = baseUrlInput.trim()
                        controller?.updateConfig { cur ->
                            val withUrl = when (selectedVendor) {
                                ProviderVendor.OLLAMA -> cur.copy(ollamaBaseUrl = trimmedUrl.ifBlank { selectedVendor.defaultBaseUrl })
                                ProviderVendor.OPENAI_COMPATIBLE -> cur.copy(customBaseUrl = trimmedUrl.ifBlank { selectedVendor.defaultBaseUrl })
                                else -> cur
                            }
                            withUrl.copy(providerVendor = selectedVendor, model = trimmedModel)
                        }
                    }
                    step = 2
                }
            )

            2 -> OnboardingPrivacyStep(
                uiState = uiState,
                installedApps = installedApps,
                onSelectWholeScreen = {
                    controller?.updateConfig { it.copy(privateAppPackage = "") }
                },
                onPickPrivateApp = { showAppPicker = true },
                onBack = { step = 1 },
                onNext = { step = 3 }
            )

            else -> OnboardingPermissionsStep(
                uiState = uiState,
                startInAssistOptIn = startInAssistOptIn,
                onToggleStartInAssist = { startInAssistOptIn = it },
                onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                onOpenOverlaySettings = onOpenOverlaySettings,
                onRequestMicPermission = onRequestMicPermission,
                onRequestScreenVision = {
                    runCatching {
                        context.startActivity(Intent(context, ProjectionPermissionActivity::class.java))
                    }
                },
                onBack = { step = 2 },
                onLaunch = {
                    onAcceptPrivacyAndFinish()
                    val canAssist = uiState.readiness.accessibilityEnabled &&
                        uiState.config.providerVendor != ProviderVendor.DEMO &&
                        uiState.readiness.providerKeyReady
                    if (startInAssistOptIn && canAssist) {
                        controller?.recommendAssistIfReady()
                    }
                    val canOverlay = runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
                    if (canOverlay) {
                        runCatching { FloatingCompanionService.start(context) }
                    }
                }
            )
        }
    }
}

@Composable
private fun OnboardingWelcomeStep(
    uiState: SkyTapUiState,
    previewSeed: Int,
    onReplayPreview: () -> Unit,
    onTryDryRunDemo: () -> Unit,
    onNext: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Card(
        colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant),
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(
                text = "Your phone's voice & screen agent",
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface
            )
            Text(
                text = "Speak or type what you want done. SkyTap reads visible UI labels, checks safety first, and flies right to the button — using your own AI key or offline Demo mode.",
                fontSize = 14.sp,
                color = colors.onSurfaceVariant,
                lineHeight = 20.sp
            )

            PracticeStagePreview(
                previewSeed = previewSeed,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(176.dp)
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onTryDryRunDemo,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("See it work first", fontSize = 13.sp, maxLines = 1)
                }
                TextButton(onClick = onReplayPreview) {
                    Text("Replay", fontSize = 12.sp)
                }
            }

            if (uiState.currentRunSteps.isNotEmpty() || uiState.latestReply.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = colors.surface,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "Instant Offline Dry-Run Preview",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = colors.tertiary
                        )
                        Text(
                            text = uiState.latestReply.ifBlank { uiState.statusDetail },
                            fontSize = 13.sp,
                            color = colors.onSurface
                        )
                        uiState.currentRunSteps.lastOrNull()?.let { step ->
                            Text(
                                text = "${step.redactedCommand}  •  ${step.verdict}",
                                fontSize = 11.sp,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }

    Button(
        onClick = onNext,
        modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.buttonColors(containerColor = colors.primary)
    ) {
        Text(
            text = "Continue — Pick AI Model",
            color = colors.onPrimary,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun PracticeStagePreview(
    previewSeed: Int,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val animatorsEnabled = remember(previewSeed) {
        runCatching { ValueAnimator.areAnimatorsEnabled() }.getOrDefault(true)
    }
    val progress = if (animatorsEnabled) {
        val transition = rememberInfiniteTransition(label = "practice_stage_$previewSeed")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2_400, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "drop_flight"
        ).value
    } else {
        0.78f
    }

    val frameBg = colors.surface
    val frameBorder = colors.outlineVariant
    val mockRowColor = colors.surfaceVariant
    val primaryColor = colors.primary
    val accentEmerald = colors.tertiary

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(frameBg)
            .padding(10.dp),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val phoneW = (w * 0.62f).coerceAtMost(240.dp.toPx())
            val phoneH = h * 0.94f
            val left = (w - phoneW) / 2f
            val top = (h - phoneH) / 2f

            // Mini-phone body
            drawRoundRect(
                color = mockRowColor.copy(alpha = 0.45f),
                topLeft = Offset(left, top),
                size = Size(phoneW, phoneH),
                cornerRadius = CornerRadius(18.dp.toPx(), 18.dp.toPx())
            )
            drawRoundRect(
                color = frameBorder,
                topLeft = Offset(left, top),
                size = Size(phoneW, phoneH),
                cornerRadius = CornerRadius(18.dp.toPx(), 18.dp.toPx()),
                style = Stroke(width = 1.5.dp.toPx())
            )

            // Status notch pill
            val notchW = phoneW * 0.28f
            drawRoundRect(
                color = frameBorder,
                topLeft = Offset(left + (phoneW - notchW) / 2f, top + 8.dp.toPx()),
                size = Size(notchW, 4.dp.toPx()),
                cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx())
            )

            // Mock search bar row
            val padX = 14.dp.toPx()
            val searchTop = top + 22.dp.toPx()
            val searchH = 22.dp.toPx()
            drawRoundRect(
                color = mockRowColor,
                topLeft = Offset(left + padX, searchTop),
                size = Size(phoneW - padX * 2, searchH),
                cornerRadius = CornerRadius(8.dp.toPx(), 8.dp.toPx())
            )

            // Mock list card rows
            val row1Top = searchTop + searchH + 10.dp.toPx()
            drawRoundRect(
                color = mockRowColor.copy(alpha = 0.8f),
                topLeft = Offset(left + padX, row1Top),
                size = Size((phoneW - padX * 2) * 0.72f, 14.dp.toPx()),
                cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
            )
            val row2Top = row1Top + 20.dp.toPx()
            drawRoundRect(
                color = mockRowColor.copy(alpha = 0.6f),
                topLeft = Offset(left + padX, row2Top),
                size = Size((phoneW - padX * 2) * 0.54f, 12.dp.toPx()),
                cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
            )

            // Target "Search" CTA button inside mini-phone
            val btnW = phoneW * 0.44f
            val btnH = 24.dp.toPx()
            val btnLeft = left + phoneW - padX - btnW
            val btnTop = top + phoneH - padX - btnH
            drawRoundRect(
                color = primaryColor.copy(alpha = 0.24f),
                topLeft = Offset(btnLeft, btnTop),
                size = Size(btnW, btnH),
                cornerRadius = CornerRadius(10.dp.toPx(), 10.dp.toPx())
            )
            drawRoundRect(
                color = primaryColor.copy(alpha = 0.85f),
                topLeft = Offset(btnLeft, btnTop),
                size = Size(btnW, btnH),
                cornerRadius = CornerRadius(10.dp.toPx(), 10.dp.toPx()),
                style = Stroke(width = 1.2.dp.toPx())
            )

            // Quadratic Bezier flight path: bottom-left orb -> target button center
            val start = Offset(left + 20.dp.toPx(), top + phoneH * 0.65f)
            val end = Offset(btnLeft + btnW * 0.5f, btnTop + btnH * 0.5f)
            val ctrl = Offset((start.x + end.x) * 0.5f, minOf(start.y, end.y) - 34.dp.toPx())

            fun bezierPoint(t: Float): Offset {
                val u = 1f - t
                val x = u * u * start.x + 2f * u * t * ctrl.x + t * t * end.x
                val y = u * u * start.y + 2f * u * t * ctrl.y + t * t * end.y
                return Offset(x, y)
            }

            val flightT = (progress / 0.62f).coerceIn(0f, 1f)
            val rippleT = ((progress - 0.60f) / 0.40f).coerceIn(0f, 1f)

            // Tapered trail dots during flight
            if (flightT < 1f) {
                for (i in 1..5) {
                    val trailT = (flightT - i * 0.065f).coerceAtLeast(0f)
                    if (trailT > 0f) {
                        val pt = bezierPoint(trailT)
                        drawCircle(
                            color = primaryColor.copy(alpha = (0.55f - i * 0.09f).coerceAtLeast(0.08f)),
                            radius = (5.5f - i * 0.7f).dp.toPx(),
                            center = pt
                        )
                    }
                }
            }

            // Dual-ring tap ripple on landing
            if (rippleT > 0f) {
                val alpha = (1f - rippleT).coerceIn(0f, 1f)
                drawCircle(
                    color = primaryColor.copy(alpha = alpha * 0.7f),
                    radius = (8f + rippleT * 26f).dp.toPx(),
                    center = end,
                    style = Stroke(width = 2.dp.toPx())
                )
                drawCircle(
                    color = accentEmerald.copy(alpha = alpha * 0.45f),
                    radius = (4f + rippleT * 16f).dp.toPx(),
                    center = end,
                    style = Stroke(width = 1.5.dp.toPx())
                )
            }

            // Flying SkyTap Drop
            val dropCenter = bezierPoint(flightT)
            drawCircle(
                color = primaryColor.copy(alpha = 0.25f),
                radius = 12.dp.toPx(),
                center = dropCenter
            )
            drawCircle(
                color = primaryColor,
                radius = 7.dp.toPx(),
                center = dropCenter
            )
            drawCircle(
                color = Color.White,
                radius = 2.5.dp.toPx(),
                center = dropCenter
            )
        }
    }
}

@Composable
private fun OnboardingModelStep(
    selectedVendor: ProviderVendor,
    modelInput: String,
    baseUrlInput: String,
    apiKeyInput: String,
    hasSavedKey: Boolean,
    isTesting: Boolean,
    connectionResult: Pair<Boolean, String>?,
    onSelectVendor: (ProviderVendor) -> Unit,
    onModelChange: (String) -> Unit,
    onBaseUrlChange: (String) -> Unit,
    onApiKeyChange: (String) -> Unit,
    onCheckAndSave: () -> Unit,
    onUseDemoForNow: () -> Unit,
    onBack: () -> Unit,
    onNext: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Card(
        colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant),
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = "Pick your AI model & key",
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface
            )
            Text(
                text = "Bring your own key (encrypted in AndroidKeyStore) or stay offline in Demo mode. Keys are never logged or shown again.",
                fontSize = 13.sp,
                color = colors.onSurfaceVariant,
                lineHeight = 18.sp
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ONBOARDING_PROVIDERS.forEach { vendor ->
                    val shortLabel = when (vendor) {
                        ProviderVendor.DEMO -> "Demo"
                        ProviderVendor.GEMINI -> "Gemini"
                        ProviderVendor.OPENAI -> "OpenAI"
                        ProviderVendor.ANTHROPIC -> "Anthropic"
                        ProviderVendor.OPENROUTER -> "OpenRouter"
                        ProviderVendor.OLLAMA -> "Ollama"
                        ProviderVendor.OPENAI_COMPATIBLE -> "Custom"
                    }
                    FilterChip(
                        selected = selectedVendor == vendor,
                        onClick = { onSelectVendor(vendor) },
                        label = { Text(shortLabel, fontSize = 12.sp) }
                    )
                }
            }

            if (selectedVendor == ProviderVendor.DEMO) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = colors.surface,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Offline Demo uses scripted actions on a simulated screen — zero network calls and no API key required.",
                        fontSize = 13.sp,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            } else {
                OutlinedTextField(
                    value = modelInput,
                    onValueChange = onModelChange,
                    label = { Text("Model ID") },
                    placeholder = { Text(selectedVendor.defaultModel) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                if (selectedVendor == ProviderVendor.OLLAMA) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf("qwen3.5:4b", "qwen2.5vl:7b", "qwen3-vl:8b").forEach { preset ->
                            FilterChip(
                                selected = modelInput.trim().equals(preset, ignoreCase = true),
                                onClick = { onModelChange(preset) },
                                label = { Text(preset, fontSize = 11.sp) }
                            )
                        }
                    }
                }

                if (selectedVendor == ProviderVendor.OLLAMA || selectedVendor == ProviderVendor.OPENAI_COMPATIBLE) {
                    OutlinedTextField(
                        value = baseUrlInput,
                        onValueChange = onBaseUrlChange,
                        label = { Text("Server Base URL") },
                        supportingText = {
                            Text(
                                "Use http://127.0.0.1:11434/v1 (Termux or adb reverse) or your PC's Wi-Fi IP like http://192.168.1.5:11434/v1 (with OLLAMA_HOST=0.0.0.0).",
                                fontSize = 11.sp
                            )
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                OutlinedTextField(
                    value = apiKeyInput,
                    onValueChange = onApiKeyChange,
                    label = {
                        Text(
                            when {
                                hasSavedKey -> "API Key saved in KeyStore (paste to replace)"
                                selectedVendor.requiresKey -> "Paste ${selectedVendor.displayName} API Key"
                                else -> "Optional Bearer Token"
                            }
                        )
                    },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Button(
                    onClick = onCheckAndSave,
                    enabled = !isTesting,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = colors.primary)
                ) {
                    if (isTesting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = colors.onPrimary
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Checking connection…", color = colors.onPrimary, fontWeight = FontWeight.Bold)
                    } else {
                        Text("Check & Save", color = colors.onPrimary, fontWeight = FontWeight.Bold)
                    }
                }

                connectionResult?.let { (ok, msg) ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (ok) colors.tertiary.copy(alpha = 0.16f) else colors.errorContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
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

            TextButton(
                onClick = onUseDemoForNow,
                modifier = Modifier.align(Alignment.End)
            ) {
                Text("Use Demo for now")
            }
        }
    }

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onClick = onBack, modifier = Modifier.weight(1f)) {
            Text("Back")
        }
        Button(
            onClick = onNext,
            modifier = Modifier.weight(1.6f),
            colors = ButtonDefaults.buttonColors(containerColor = colors.primary)
        ) {
            Text("Continue — Privacy", color = colors.onPrimary, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun OnboardingPrivacyStep(
    uiState: SkyTapUiState,
    installedApps: List<InstalledAppInfo>,
    onSelectWholeScreen: () -> Unit,
    onPickPrivateApp: () -> Unit,
    onBack: () -> Unit,
    onNext: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val cfg = uiState.config
    val vendor = cfg.providerVendor
    val isPrivateMode = cfg.privateAppPackage.isNotBlank()
    val lockedAppLabel = remember(cfg.privateAppPackage, installedApps) {
        installedApps.firstOrNull { it.packageName == cfg.privateAppPackage }?.label
            ?: cfg.privateAppPackage
    }

    val privacyHeadline = when (vendor) {
        ProviderVendor.DEMO -> "Offline Demo — nothing leaves your phone"
        ProviderVendor.OLLAMA -> "Local Ollama — sends UI elements & masked screenshots to ${cfg.baseUrlFor(ProviderVendor.OLLAMA)}"
        else -> "Sends UI elements & masked screenshots to ${vendor.displayName}"
    }
    val privacySubtext = when (vendor) {
        ProviderVendor.DEMO -> "All commands run locally on a simulated screen with zero network requests."
        ProviderVendor.OLLAMA -> "Traffic goes only to your configured Ollama endpoint. Zero cloud relay or telemetry."
        else -> "Direct BYOK request to ${vendor.displayName} (${cfg.model.ifBlank { vendor.defaultModel }}). No middleman server, zero telemetry."
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant),
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = "What leaves your phone",
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface
            )

            // Dynamic Provider Privacy Card
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = if (vendor == ProviderVendor.DEMO) {
                    colors.tertiary.copy(alpha = 0.15f)
                } else {
                    colors.primaryContainer.copy(alpha = 0.65f)
                },
                border = BorderStroke(
                    1.dp,
                    if (vendor == ProviderVendor.DEMO) colors.tertiary else colors.primary
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = Icons.Default.Shield,
                        contentDescription = null,
                        tint = if (vendor == ProviderVendor.DEMO) colors.tertiary else colors.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = privacyHeadline,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = colors.onSurface
                        )
                        Text(
                            text = privacySubtext,
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariant,
                            lineHeight = 17.sp
                        )
                    }
                }
            }

            DisclosureBullet(
                title = "Passwords & Vaults Stay Out",
                body = "Password field text is never read; password boxes are painted black before encoding; password managers auto-pause capture."
            )
            DisclosureBullet(
                title = "Always-Ask Safety & Kill Switch",
                body = "Logins, payments/UPI, and uninstalls ALWAYS ask first. Press Volume Up + Down together or tap STOP anytime to halt instantly."
            )

            // Scope toggle: Whole Screen vs Private Mode (single-app picker)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Where can SkyTap work?",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    color = colors.onSurface
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = !isPrivateMode,
                        onClick = onSelectWholeScreen,
                        label = { Text("Whole Screen", fontSize = 12.sp) }
                    )
                    FilterChip(
                        selected = isPrivateMode,
                        onClick = onPickPrivateApp,
                        label = { Text("Private Mode (1 app)", fontSize = 12.sp) }
                    )
                }
                if (isPrivateMode) {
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
                                    text = "Locked to: $lockedAppLabel",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.onSurface
                                )
                                Text(
                                    text = cfg.privateAppPackage,
                                    fontSize = 11.sp,
                                    color = colors.onSurfaceVariant
                                )
                            }
                            TextButton(onClick = onPickPrivateApp) {
                                Text("Change", fontSize = 12.sp)
                            }
                        }
                    }
                } else {
                    Text(
                        text = "SkyTap can help across any open app (still skipping password vaults).",
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariant
                    )
                }
            }
        }
    }

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onClick = onBack, modifier = Modifier.weight(1f)) {
            Text("Back")
        }
        Button(
            onClick = onNext,
            modifier = Modifier.weight(1.6f),
            colors = ButtonDefaults.buttonColors(containerColor = colors.primary)
        ) {
            Text("I Understand", color = colors.onPrimary, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun OnboardingPermissionsStep(
    uiState: SkyTapUiState,
    startInAssistOptIn: Boolean,
    onToggleStartInAssist: (Boolean) -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onRequestScreenVision: () -> Unit,
    onBack: () -> Unit,
    onLaunch: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val r = uiState.readiness
    val items = listOf(
        OnboardingPermissionSpec(
            title = "Accessibility Service",
            detail = "Read visible UI labels & tap, scroll, or type when you ask",
            granted = r.accessibilityEnabled,
            onGrant = onOpenAccessibilitySettings
        ),
        OnboardingPermissionSpec(
            title = "Display Over Other Apps",
            detail = "Floating companion orb, STOP pill & confirmation prompt",
            granted = r.overlayPermissionGranted,
            onGrant = onOpenOverlaySettings
        ),
        OnboardingPermissionSpec(
            title = "Microphone",
            detail = "On-device Push-to-Talk voice input",
            granted = r.microphoneGranted,
            onGrant = onRequestMicPermission
        ),
        OnboardingPermissionSpec(
            title = "Screen Vision",
            detail = "Optional masked screenshots for full visual accuracy",
            granted = r.screenCaptureActive,
            onGrant = onRequestScreenVision
        )
    )
    val firstUngrantedIndex = items.indexOfFirst { !it.granted }
    val canRecommendAssist = r.accessibilityEnabled &&
        uiState.config.providerVendor != ProviderVendor.DEMO &&
        r.providerKeyReady

    Card(
        colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant),
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "Permissions & Launch",
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface
            )
            Text(
                text = "Granted permissions fold away automatically. You can skip any now and start safely in Dry-run.",
                fontSize = 13.sp,
                color = colors.onSurfaceVariant
            )

            items.forEachIndexed { index, spec ->
                FoldableOnboardingPermissionRow(
                    spec = spec,
                    isNextNeeded = index == firstUngrantedIndex
                )
            }

            // Opt-in Assist mode checkbox when Accessibility + live key are ready
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = colors.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = canRecommendAssist) {
                            onToggleStartInAssist(!startInAssistOptIn)
                        }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = startInAssistOptIn && canRecommendAssist,
                        onCheckedChange = { onToggleStartInAssist(it) },
                        enabled = canRecommendAssist
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "Start in Assist mode (ready)",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (canRecommendAssist) colors.onSurface else colors.onSurfaceVariant
                        )
                        Text(
                            text = if (canRecommendAssist) {
                                "Accessibility & live model are ready. Unchecked starts in safe Dry-run."
                            } else {
                                "Needs Accessibility + a live model key — will start safely in Dry-run."
                            },
                            fontSize = 11.sp,
                            color = colors.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onClick = onBack, modifier = Modifier.weight(1f)) {
            Text("Back")
        }
        Button(
            onClick = onLaunch,
            modifier = Modifier.weight(1.6f),
            colors = ButtonDefaults.buttonColors(containerColor = colors.primary)
        ) {
            Text("Launch SkyTap", color = colors.onPrimary, fontWeight = FontWeight.Bold)
        }
    }
}

private data class OnboardingPermissionSpec(
    val title: String,
    val detail: String,
    val granted: Boolean,
    val onGrant: () -> Unit
)

@Composable
private fun FoldableOnboardingPermissionRow(
    spec: OnboardingPermissionSpec,
    isNextNeeded: Boolean
) {
    val colors = MaterialTheme.colorScheme
    if (spec.granted) {
        // Auto-folded compact green "Allowed" chip row
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = colors.tertiary.copy(alpha = 0.14f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        tint = colors.tertiary,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = spec.title,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurface
                    )
                }
                Text(
                    text = "Allowed",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.tertiary
                )
            }
        }
    } else {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = if (isNextNeeded) colors.primaryContainer.copy(alpha = 0.45f) else colors.surface,
            border = if (isNextNeeded) BorderStroke(1.5.dp, colors.primary) else null,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = spec.title,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.onSurface,
                            fontSize = 14.sp
                        )
                        if (isNextNeeded) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = colors.primary
                            ) {
                                Text(
                                    text = "Next",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = colors.onPrimary,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = spec.detail,
                        color = colors.onSurfaceVariant,
                        fontSize = 12.sp,
                        lineHeight = 16.sp
                    )
                }
                if (isNextNeeded) {
                    Button(
                        onClick = spec.onGrant,
                        colors = ButtonDefaults.buttonColors(containerColor = colors.primary)
                    ) {
                        Text("Enable", fontSize = 12.sp, color = colors.onPrimary, fontWeight = FontWeight.Bold)
                    }
                } else {
                    OutlinedButton(onClick = spec.onGrant) {
                        Text("Enable", fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun DisclosureBullet(title: String, body: String) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = colors.primary)
        Text(body, fontSize = 13.sp, color = colors.onSurfaceVariant, lineHeight = 18.sp)
    }
}

@Composable
fun PermissionRow(
    title: String,
    detail: String,
    granted: Boolean,
    onGrant: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface, RoundedCornerShape(14.dp))
            .padding(12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, fontWeight = FontWeight.Medium, color = colors.onSurface, fontSize = 14.sp)
            Text(detail, color = colors.onSurfaceVariant, fontSize = 12.sp)
        }
        if (granted) {
            Text("Allowed", color = colors.tertiary, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        } else {
            OutlinedButton(onClick = onGrant) {
                Text("Enable", fontSize = 12.sp)
            }
        }
    }
}

/**
 * Shared searchable Compose AlertDialog backed by [SkyTapController.installedLaunchableApps],
 * showing human-readable app display names with package subtitles.
 */
@Composable
internal fun InstalledAppPickerDialog(
    title: String,
    controller: SkyTapController,
    selectedPackage: String = "",
    onSelect: (InstalledAppInfo) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var apps by remember { mutableStateOf<List<InstalledAppInfo>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var query by remember { mutableStateOf("") }

    LaunchedEffect(controller) {
        loading = true
        apps = controller.installedLaunchableApps()
        loading = false
    }

    val filtered = remember(apps, query) {
        val q = query.trim()
        if (q.isEmpty()) {
            apps
        } else {
            apps.filter {
                it.label.contains(q, ignoreCase = true) ||
                    it.packageName.contains(q, ignoreCase = true)
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surface,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Apps,
                    contentDescription = null,
                    tint = colors.primary
                )
                Text(title, color = colors.onSurface, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Search installed apps…") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    trailingIcon = if (query.isNotEmpty()) {
                        {
                            IconButton(onClick = { query = "" }) {
                                Icon(Icons.Default.Close, contentDescription = "Clear search")
                            }
                        }
                    } else null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                when {
                    loading -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(160.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp))
                        }
                    }
                    filtered.isEmpty() -> {
                        Text(
                            text = if (apps.isEmpty()) {
                                "No launchable apps found."
                            } else {
                                "No apps match \"$query\"."
                            },
                            color = colors.onSurfaceVariant,
                            fontSize = 13.sp
                        )
                    }
                    else -> {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 320.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(filtered, key = { it.packageName }) { app ->
                                val isSelected = app.packageName == selectedPackage
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (isSelected) colors.primaryContainer else colors.surfaceVariant,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onSelect(app) }
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(30.dp)
                                                    .clip(CircleShape)
                                                    .background(colors.primary.copy(alpha = 0.18f)),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(
                                                    text = app.label.firstOrNull()?.uppercase() ?: "A",
                                                    color = colors.primary,
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 13.sp
                                                )
                                            }
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    text = app.label,
                                                    fontSize = 14.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = colors.onSurface,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    text = app.packageName,
                                                    fontSize = 11.sp,
                                                    color = colors.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                        if (isSelected) {
                                            Icon(
                                                imageVector = Icons.Default.Check,
                                                contentDescription = "Selected",
                                                tint = colors.primary,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        }
    )
}
