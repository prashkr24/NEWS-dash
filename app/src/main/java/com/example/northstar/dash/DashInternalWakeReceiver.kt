package com.example.northstar.dash

import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.util.Log
import androidx.core.content.IntentCompat
import com.example.northstar.data.DashPrefs

/**
 * Dedicated NON-EXPORTED (`android:exported="false"`) manifest receiver for mutable OS
 * `PendingIntent` callbacks:
 *  - [ACTION_WIFI_NET_AVAILABLE]: Fired by `ConnectivityManager.requestNetwork(outdoorReq, pi)`.
 *  - [ACTION_BLE_BIKE_WAKE]: Fired by hardware-offloaded `BluetoothLeScanner.startScan(..., pi)`
 *    when the user opts into Experimental BLE (JioTag 2 / Find Hub `0xFEAA` proximity hint).
 *
 * Keeping this receiver non-exported prevents any third-party app from spoofing mutable
 * PendingIntents or forging EXTRA_NETWORK / BLE scan results.
 */
class DashInternalWakeReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "DashInternalWake"
        const val ACTION_WIFI_NET_AVAILABLE = "com.example.northstar.internal.ACTION_WIFI_NET_AVAILABLE"
        const val ACTION_BLE_BIKE_WAKE = "com.example.northstar.internal.ACTION_BLE_BIKE_WAKE"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appCtx = context.applicationContext
        if (!DashPrefs.wirelessAutoConnect(appCtx)) return

        val pendingResult = goAsync()
        Thread {
            try {
                when (action) {
                    ACTION_WIFI_NET_AVAILABLE -> {
                        val net = IntentCompat.getParcelableExtra(
                            intent,
                            ConnectivityManager.EXTRA_NETWORK,
                            Network::class.java,
                        )
                        val seq = intent.data?.lastPathSegment?.toIntOrNull() ?: 0
                        Log.i(TAG, "OS Wi-Fi demand PendingIntent delivered (seq=$seq, net=$net)")
                        FastReconnectManager.onWifiNetworkPendingIntent(appCtx, net, seq)
                    }
                    ACTION_BLE_BIKE_WAKE -> {
                        val errCode = intent.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, -1)
                        if (errCode != -1) {
                            Log.w(TAG, "Hardware BLE PendingIntent scan error code=$errCode")
                            return@Thread
                        }
                        val results: List<ScanResult> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableArrayListExtra(
                                BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT,
                                ScanResult::class.java,
                            ).orEmpty()
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableArrayListExtra<ScanResult>(
                                BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT
                            ).orEmpty()
                        }
                        val maxRssi = results.maxOfOrNull { it.rssi } ?: Int.MIN_VALUE
                        FastReconnectManager.onBleProximityHint(appCtx, maxRssi, results.size)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "onReceive($action) failed: ${e.message}")
            } finally {
                runCatching { pendingResult.finish() }
            }
        }.start()
    }
}
