package com.skytap.mobile

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import com.skytap.core.model.AgentMode
import com.skytap.mobile.overlay.FloatingCompanionService
import com.skytap.mobile.service.ProjectionPermissionActivity
import com.skytap.mobile.service.ScreenCaptureService
import com.skytap.mobile.ui.OnboardingScreen
import com.skytap.mobile.ui.SkyTapApp
import com.skytap.mobile.ui.SkyTapTheme

class MainActivity : ComponentActivity() {

    private val controller by lazy { (application as SkyTapApplication).controller }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        controller.refreshReadiness()
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        controller.refreshReadiness()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        if (savedInstanceState == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        setContent {
            val uiState by controller.uiState.collectAsState()
            SkyTapTheme(themeMode = uiState.config.themeMode) {

                if (!uiState.config.onboardingComplete) {
                    OnboardingScreen(
                        uiState = uiState,
                        onTryDryRunDemo = {
                            controller.submitCommand("scroll down", overrideMode = AgentMode.DRY_RUN)
                        },
                        onOpenAccessibilitySettings = { openAccessibilitySettings() },
                        onOpenOverlaySettings = { openOverlaySettings() },
                        onRequestMicPermission = { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                        onAcceptPrivacyAndFinish = {
                            controller.updateConfig {
                                it.copy(onboardingComplete = true, privacyConsentAccepted = true)
                            }
                        }
                    )
                } else {
                    SkyTapApp(
                        controller = controller,
                        uiState = uiState,
                        onOpenAccessibilitySettings = { openAccessibilitySettings() },
                        onOpenOverlaySettings = { openOverlaySettings() },
                        onRequestMicPermission = { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                        onToggleOverlayService = { enable ->
                            if (enable) {
                                if (!Settings.canDrawOverlays(this)) {
                                    openOverlaySettings()
                                } else {
                                    FloatingCompanionService.start(this)
                                }
                            } else {
                                FloatingCompanionService.stop(this)
                            }
                        },
                        onToggleScreenCapture = { enable ->
                            if (enable) {
                                startActivity(Intent(this, ProjectionPermissionActivity::class.java))
                            } else {
                                ScreenCaptureService.stop(this)
                            }
                        }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        controller.refreshReadiness()
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: ActivityNotFoundException) {
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
    }

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    )
                )
            }
        }
    }
}

