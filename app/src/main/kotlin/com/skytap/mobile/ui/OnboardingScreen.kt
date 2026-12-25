package com.skytap.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.skytap.core.model.AgentMode
import com.skytap.mobile.controller.SkyTapUiState

@Composable
fun OnboardingScreen(
    uiState: SkyTapUiState,
    onTryDryRunDemo: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onAcceptPrivacyAndFinish: () -> Unit
) {
    var step by remember { mutableIntStateOf(0) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DeepSlate)
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Spacer(Modifier.height(20.dp))
        Text(
            text = "SkyTap",
            fontSize = 32.sp,
            fontWeight = FontWeight.Bold,
            color = SkyCyan
        )
        Text(
            text = "Talk, it taps. Step ${step + 1} of 3",
            fontSize = 14.sp,
            color = Color(0xFF94A3B8)
        )

        when (step) {
            0 -> {
                Card(
                    colors = CardDefaults.cardColors(containerColor = CardSlate),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            "Your phone's voice & screen agent",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White
                        )
                        Text(
                            "Speak or type what you want done. SkyTap reads the screen, plans one action per line, checks safety first, and acts across any app — using your own API key (Gemini, OpenAI, Anthropic, OpenRouter, Ollama) or completely offline Demo mode.",
                            fontSize = 14.sp,
                            color = Color(0xFFCBD5E1),
                            lineHeight = 20.sp
                        )
                        OutlinedButton(
                            onClick = onTryDryRunDemo,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("See it work first (Offline Dry-Run, no permissions)")
                        }
                        if (uiState.currentRunSteps.isNotEmpty()) {
                            Text(
                                "Dry-run result: ${uiState.statusDetail}",
                                fontSize = 13.sp,
                                color = EmeraldOk
                            )
                        }
                    }
                }

                Button(
                    onClick = { step = 1 },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = SkyCyan)
                ) {
                    Text("Continue to Privacy Disclosure", color = Color(0xFF062033), fontWeight = FontWeight.Bold)
                }
            }

            1 -> {
                Card(
                    colors = CardDefaults.cardColors(containerColor = CardSlate),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            "What leaves your phone",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White
                        )
                        DisclosureBullet(
                            "Offline Demo & Local Ollama",
                            "Nothing leaves your device or local network."
                        )
                        DisclosureBullet(
                            "Cloud Models (BYOK)",
                            "When you run a request, SkyTap sends your current screenshot, visible UI labels, and prompt directly to the provider you choose. No middleman server, zero telemetry."
                        )
                        DisclosureBullet(
                            "Passwords & Vaults Stay Out",
                            "Password field text is never read; password boxes are painted black before encoding; password manager apps pause capture automatically."
                        )
                        DisclosureBullet(
                            "Always-Ask Safety & Kill Switch",
                            "Logins, payments/UPI, and uninstalls ALWAYS ask first. Press Volume Up + Down together (or double-tap Volume Down, or tap STOP) anytime to halt instantly."
                        )
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = { step = 0 }, modifier = Modifier.weight(1f)) {
                        Text("Back")
                    }
                    Button(
                        onClick = { step = 2 },
                        modifier = Modifier.weight(1.6f),
                        colors = ButtonDefaults.buttonColors(containerColor = SkyCyan)
                    ) {
                        Text("I Understand", color = Color(0xFF062033), fontWeight = FontWeight.Bold)
                    }
                }
            }

            else -> {
                Card(
                    colors = CardDefaults.cardColors(containerColor = CardSlate),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            "Optional permissions for live control",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White
                        )
                        Text(
                            "You can skip these now and stay in Offline Dry-run, or grant them to let SkyTap work across your apps.",
                            fontSize = 13.sp,
                            color = Color(0xFFCBD5E1)
                        )

                        PermissionRow(
                            title = "Accessibility Service",
                            detail = "Read UI labels & tap/scroll/type for you",
                            granted = uiState.readiness.accessibilityEnabled,
                            onGrant = onOpenAccessibilitySettings
                        )
                        PermissionRow(
                            title = "Draw Over Other Apps",
                            detail = "Floating companion orb, STOP pill & confirmation prompt",
                            granted = uiState.readiness.overlayPermissionGranted,
                            onGrant = onOpenOverlaySettings
                        )
                        PermissionRow(
                            title = "Microphone",
                            detail = "On-device Push-to-Talk voice input",
                            granted = uiState.readiness.microphoneGranted,
                            onGrant = onRequestMicPermission
                        )
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = { step = 1 }, modifier = Modifier.weight(1f)) {
                        Text("Back")
                    }
                    Button(
                        onClick = onAcceptPrivacyAndFinish,
                        modifier = Modifier.weight(1.6f),
                        colors = ButtonDefaults.buttonColors(containerColor = SkyCyan)
                    ) {
                        Text("Launch SkyTap", color = Color(0xFF062033), fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun DisclosureBullet(title: String, body: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = SkyCyan)
        Text(body, fontSize = 13.sp, color = Color(0xFFCBD5E1), lineHeight = 18.sp)
    }
}

@Composable
fun PermissionRow(
    title: String,
    detail: String,
    granted: Boolean,
    onGrant: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(SurfaceSlate, RoundedCornerShape(14.dp))
            .padding(12.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium, color = Color.White, fontSize = 14.sp)
            Text(detail, color = Color(0xFF94A3B8), fontSize = 12.sp)
        }
        if (granted) {
            Text("Ready", color = EmeraldOk, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        } else {
            OutlinedButton(onClick = onGrant) {
                Text("Enable", fontSize = 12.sp)
            }
        }
    }
}
