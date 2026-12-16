package com.example.northstar.dash

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import com.example.northstar.viewmodel.ConnStage
import com.example.northstar.viewmodel.DashViewModel

/**
 * Quick Settings "WayDash Ride" tile — deterministic 1-tap connect & recovery path.
 *
 * Covers the home-Wi-Fi blind spot and Android 17 WIU (While-In-Use) audio/location requirements:
 * tapping the tile unlocks if needed and launches the non-exported [RideConnectActivity] with
 * full foreground privileges to initiate a pre-approved `WifiNetworkSpecifier` link.
 */
class WayDashRideTileService : TileService() {
    companion object {
        private const val TAG = "WayDashRideTile"

        fun requestSync(context: Context) {
            runCatching {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, WayDashRideTileService::class.java),
                )
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val launch: () -> Unit = {
            val intent = Intent(this, RideConnectActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(
                    this,
                    4790,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                runCatching { startActivityAndCollapse(pi) }
                    .onFailure { Log.w(TAG, "startActivityAndCollapse(pi) failed: ${it.message}") }
            } else {
                @Suppress("DEPRECATION")
                runCatching { startActivityAndCollapse(intent) }
                    .onFailure { Log.w(TAG, "startActivityAndCollapse(intent) failed: ${it.message}") }
            }
            Unit
        }
        if (isLocked) {
            unlockAndRun(launch)
        } else {
            launch()
        }
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val ui = DashViewModel.getInstance(applicationContext).ui.value
        val ssid = ui.ssid.ifBlank { "Tripper Dash" }
        when (ui.stage) {
            ConnStage.STREAMING -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = "WayDash"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = "Linked · $ssid"
                }
            }
            ConnStage.WIFI, ConnStage.AUTH -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = "WayDash"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = "Linking…"
                }
            }
            else -> {
                tile.state = Tile.STATE_INACTIVE
                tile.label = "WayDash Ride"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = if (ui.ssid.isNotBlank()) "Tap to link $ssid" else "Tap to link bike"
                }
            }
        }
        tile.updateTile()
    }
}
