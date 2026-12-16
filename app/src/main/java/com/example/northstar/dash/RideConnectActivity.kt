package com.example.northstar.dash

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import com.example.northstar.MainActivity
import com.example.northstar.viewmodel.DashViewModel

/**
 * Non-exported (`android:exported="false"`) trampoline activity used ONLY by:
 *  - [WayDashRideTileService] (Quick Settings "WayDash Ride" tile)
 *  - Background FGS-denial recovery notifications
 *
 * Launching a real foreground activity establishes Android 17 While-In-Use (WIU) privileges for
 * location, audio/TTS, `connectedDevice|location` FGS, and pre-approved `WifiNetworkSpecifier`
 * connections, while keeping [MainActivity] protected from external app action spoofing.
 */
class RideConnectActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Clear any background failure budget / manual disconnect latch — explicit user ride start.
        FastReconnectManager.clearFailureBudgetForExplicitRide(applicationContext)
        DashViewModel.getInstance(applicationContext).connect(fromRideTrigger = true)

        val mainIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        startActivity(mainIntent)
        finish()
    }
}
