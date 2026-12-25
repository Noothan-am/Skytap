package com.skytap.mobile.service

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Translucent helper activity to trigger Android's system MediaProjection consent dialog.
 * Supports launching from both MainActivity and the floating overlay (FLAG_ACTIVITY_NEW_TASK)
 * without bringing MainActivity to the foreground on completion or cancellation.
 */
class ProjectionPermissionActivity : ComponentActivity() {
    private val launcher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            ScreenCaptureService.start(this, result.resultCode, result.data!!)
        }
        finishCleanly()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            runCatching {
                launcher.launch(mgr.createScreenCaptureIntent())
            }.onFailure {
                finishCleanly()
            }
        }
    }

    private fun finishCleanly() {
        val launchedFromOverlay = ((intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_NEW_TASK) != 0
        if (launchedFromOverlay) {
            runCatching { moveTaskToBack(true) }
        }
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        fun createOverlayLaunchIntent(context: Context): Intent =
            Intent(context, ProjectionPermissionActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
            }
    }
}

