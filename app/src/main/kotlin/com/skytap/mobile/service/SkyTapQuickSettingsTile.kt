package com.skytap.mobile.service

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.skytap.mobile.R
import com.skytap.mobile.overlay.FloatingCompanionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Android Quick Settings tile (API 29+) for toggling the SkyTap Floating Companion
 * from any app without leaving the current screen.
 */
class SkyTapQuickSettingsTile : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observeJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        renderTile(FloatingCompanionService.isRunning.value)
        observeJob?.cancel()
        observeJob = scope.launch {
            FloatingCompanionService.isRunning.collect { running ->
                renderTile(running)
            }
        }
    }

    override fun onStopListening() {
        observeJob?.cancel()
        observeJob = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        if (FloatingCompanionService.isRunning.value) {
            FloatingCompanionService.stop(this)
            renderTile(active = false)
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            openOverlayPermissionSettings()
            renderTile(active = false)
            return
        }

        FloatingCompanionService.start(this)
        renderTile(active = true)
    }

    override fun onDestroy() {
        observeJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun renderTile(active: Boolean) {
        val tile = qsTile ?: return
        tile.label = getString(R.string.qs_tile_label)
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = getString(
            if (active) R.string.qs_tile_subtitle_active else R.string.qs_tile_subtitle_inactive
        )
        tile.updateTile()
    }

    private fun openOverlayPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                REQUEST_CODE_OVERLAY_PERMISSION,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            runCatching { startActivityAndCollapse(pendingIntent) }
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            runCatching { startActivityAndCollapse(intent) }
        }
    }

    companion object {
        private const val REQUEST_CODE_OVERLAY_PERMISSION = 4110

        /**
         * Notify Android's Quick Settings shade to refresh this active tile when
         * [FloatingCompanionService] starts or stops.
         */
        fun requestListeningState(context: Context) {
            runCatching {
                TileService.requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, SkyTapQuickSettingsTile::class.java)
                )
            }
        }
    }
}
