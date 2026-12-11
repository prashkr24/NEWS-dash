package com.example.northstar.dash

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.util.Log
import androidx.core.content.IntentCompat
import com.example.northstar.data.DashPrefs
import com.example.northstar.viewmodel.DashViewModel

/**
 * Manifest receiver that wakes WayDash in the background (with phone screen OFF in pocket):
 *  - [ACTION_WIFI_NET_AVAILABLE]: OS-managed `ConnectivityManager.registerNetworkCallback(..., PendingIntent)`
 *    delivery that survives process death and wakes WayDash in <100ms the instant Android joins
 *    `RE_*` — whether via Saved Wi-Fi (`ACTION_WIFI_ADD_NETWORKS`) or [android.net.wifi.WifiNetworkSuggestion]!
 *  - [WifiManager.ACTION_WIFI_NETWORK_SUGGESTION_POST_CONNECTION]: Fired by Android OS the
 *    moment the phone auto-joins the bike's `RE_*` Wi-Fi via [FastReconnectManager].
 *  - [BluetoothDevice.ACTION_ACL_CONNECTED] / [BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED] /
 *    [BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED]: When the rider's helmet, audio, or bike
 *    Bluetooth links, pre-registers non-internet Wi-Fi demand and wakes the Wi-Fi scanner across
 *    the Tripper Dash's 15–55s cold-boot window while screen-off.
 *  - [ACTION_BLE_BIKE_WAKE]: Hardware-offloaded zero-battery BLE `PendingIntent` wakeup when
 *    the bike's Bluetooth/Tripper radio or paired JioTag 2 comes in range.
 *  - [Intent.ACTION_BOOT_COMPLETED] / [Intent.ACTION_MY_PACKAGE_REPLACED]: Re-arms passive
 *    Wi-Fi suggestions, PendingIntent network watcher, motion sensor, BLE filters, and scan watchers.
 */
class DashAutoConnectReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "DashAutoReceiver"
        const val ACTION_BLE_BIKE_WAKE = "com.example.northstar.ACTION_BLE_BIKE_WAKE"
        const val ACTION_WIFI_NET_AVAILABLE = "com.example.northstar.ACTION_WIFI_NET_AVAILABLE"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appCtx = context.applicationContext
        if (!DashPrefs.wirelessAutoConnect(appCtx)) return

        // Battery: only the "phone already joined the bike Wi-Fi" path grabs the pocket WakeLock up
        // front. Other triggers acquire their own bounded lock only when they actually start work
        // (schedulePostBluetoothChecks / onWifiNetworkPendingIntent), so ignored or rate-limited
        // broadcasts (watch/earbud reconnects, BLE re-sightings) no longer keep the CPU awake.
        if (action == WifiManager.ACTION_WIFI_NETWORK_SUGGESTION_POST_CONNECTION) {
            FastReconnectManager.acquirePocketWakeLock(appCtx)
        }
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
                        Log.i(TAG, "OS Wi-Fi PendingIntent fired (net=$net) → checking bike Wi-Fi immediately")
                        FastReconnectManager.onWifiNetworkPendingIntent(appCtx, net)
                    }
                    WifiManager.ACTION_WIFI_NETWORK_SUGGESTION_POST_CONNECTION -> {
                        Log.i(TAG, "OS auto-joined suggested bike Wi-Fi → starting Dash session in background")
                        FastReconnectManager.ensureWatchersRegistered(appCtx)
                        DashViewModel.getInstance(appCtx).autoConnectFromBackground()
                    }
                    BluetoothDevice.ACTION_ACL_CONNECTED -> {
                        if (FastReconnectManager.isWakeRelevantBtIntent(appCtx, intent)) {
                            Log.i(TAG, "Bluetooth ACL connected → scheduling screen-off bike Wi-Fi scans (0s..60s)")
                            FastReconnectManager.schedulePostBluetoothChecks(appCtx, triggerActiveScans = true)
                        }
                    }
                    BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
                    BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                        val st = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                        if (st == BluetoothProfile.STATE_CONNECTED &&
                            FastReconnectManager.isWakeRelevantBtIntent(appCtx, intent)
                        ) {
                            Log.i(TAG, "Bluetooth profile connected ($action) → scheduling screen-off bike Wi-Fi scans")
                            FastReconnectManager.schedulePostBluetoothChecks(appCtx, triggerActiveScans = true)
                        }
                    }
                    ACTION_BLE_BIKE_WAKE -> {
                        Log.i(TAG, "Hardware BLE bike/tracker wake → scheduling screen-off bike Wi-Fi scans")
                        FastReconnectManager.onBleIgnitionSighting(appCtx)
                    }
                    Intent.ACTION_BOOT_COMPLETED,
                    Intent.ACTION_MY_PACKAGE_REPLACED -> {
                        Log.i(TAG, "Boot/update ($action) → syncing Wireless Auto-Connect suggestions & watchers")
                        FastReconnectManager.sync(appCtx, forceReset = false)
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
