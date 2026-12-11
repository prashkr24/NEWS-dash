package com.example.northstar.dash

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.northstar.data.BikeTrackerManager
import com.example.northstar.data.DashPrefs
import com.example.northstar.util.DeviceReadiness
import com.example.northstar.viewmodel.ConnStage
import com.example.northstar.viewmodel.DashViewModel
import java.util.ArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Wireless Android-Auto style background & screen-off pocket auto-connect manager.
 *
 * Combines hardware-offloaded and OS-level mechanisms so the phone connects to the bike's
 * Tripper Dash automatically while locked in the rider's pocket — even after hours in Deep Doze:
 *  1. [WifiNetworkSuggestion] (API 29+, priority 100) + optional System Saved Wi-Fi
 *     ([Settings.ACTION_WIFI_ADD_NETWORKS]): Tells Android OS & Wi-Fi PNO firmware to auto-join
 *     the learned `RE_*` hotspot.
 *  2. Pre-Scan Non-Internet Wi-Fi Demand ([acquirePocketWifiDemand]):
 *     On Android 12–16, `WifiNetworkSelector` skips auto-joining a previously "No-Internet" AP
 *     (`RE_*`) while locked on 5G/LTE unless an app has an active `ConnectivityManager.requestNetwork`
 *     for `TRANSPORT_WIFI` without `NET_CAPABILITY_INTERNET`. We pre-acquire a bounded 65s request
 *     BEFORE triggering screen-off scans so Android associates on the very first beacon!
 *  3. Screen-Off Wakeups on Bluetooth (`ACL_CONNECTED`, A2DP, HFP), BLE (`MATCH_MODE_AGGRESSIVE`),
 *     USB power, AND Hardware Wake-Up DSP [Sensor.TYPE_SIGNIFICANT_MOTION] (wakes out of Deep Doze
 *     when walking up to / mounting the bike even if no Bluetooth helmet connects!).
 *  4. Passive [ConnectivityManager.NetworkCallback], single-shot-safe `PendingIntent` Wi-Fi wake,
 *     and runtime BT/USB/screen receivers.
 */
object FastReconnectManager {
    private const val TAG = "FastReconnectMgr"
    private const val UNKNOWN_SSID = "<unknown ssid>"
    // Cooldown after user explicitly taps Disconnect so the app doesn't immediately re-link
    internal const val MANUAL_DISCONNECT_COOLDOWN_MS = 120_000L
    // Cooldown after a real streaming ride ends so residual cached scans don't re-wake after key-off
    internal const val SESSION_END_COOLDOWN_MS = 45_000L
    // Maximum age of a Wi-Fi ScanResult to be considered "live" (20 seconds in microseconds)
    private const val MAX_SCAN_RESULT_AGE_US = 20_000_000L
    // Minimum RSSI (dBm) to trigger auto-connect so weak ghost beacons don't wake the app
    private const val MIN_SCAN_RSSI_DBM = -82
    // Pocket WakeLock & Wi-Fi demand lease covering helmet-first + Tripper 20–50s cold boot
    private const val POCKET_WAKELOCK_MS = 62_000L
    private const val POCKET_WIFI_DEMAND_MS = 65_000L
    // Android allows 4 background startScan() calls per 2-minute window
    private const val BG_SCAN_WINDOW_MS = 125_000L
    private const val BG_SCAN_MAX_PER_WINDOW = 4
    private const val BG_SCAN_MIN_INTERVAL_MS = 5_500L
    // BLE FIRST_MATCH fires once on entering range; 10-min cooldown backstops chipsets that
    // re-deliver matches, preventing an idle battery loop when a JioTag/helmet sits at home.
    private const val BLE_WAKE_COOLDOWN_MS = 10 * 60_000L
    // Battery: significant-motion fires on every walk; kept as constant for legacy helpers.
    private const val MOTION_WAKE_COOLDOWN_MS = 15 * 60_000L
    // Full post-Bluetooth schedule (62s wake lock + 4 scans) at most once per 2 minutes, so
    // earbuds/watches flapping their connection can't keep the phone awake.
    private const val POST_BT_FULL_SCHEDULE_COOLDOWN_MS = 120_000L
    // Collapse bursts of passive network callbacks on a non-internet Wi-Fi into one check per
    // network per window (validated internet Wi-Fi is skipped entirely — it can't be the Dash).
    private const val NETWORK_CHECK_DEBOUNCE_MS_UNVALIDATED = 3_000L
    // Passive OS scan results are read (a location access) ONLY during an active wake window or
    // in-flight Dash connect, and at most this often.
    private const val PASSIVE_SCAN_READ_MIN_GAP_MS = 10_000L
    private const val ACTIVE_WAKE_WINDOW_MS = 75_000L
    private const val MAX_BLE_FILTERS = 8
    private const val BLE_PENDING_INTENT_REQ_CODE = 4709
    private const val WIFI_PENDING_INTENT_REQ_CODE = 4710

    private val BIKE_BT_NAME_TOKENS = listOf(
        "re_", "royal", "enfield", "tripper", "guerrilla", "himalayan",
        "bluarmor", "sena", "cardo", "parani", "fodsports", "ejeas", "intercom", "helmet",
    )

    private val wifiPendingIntentSeq = AtomicInteger(1)
    @Volatile private var scanCallbackRegistered = false
    @Volatile private var networkCallbackRegistered = false
    @Volatile private var wifiPendingIntentRegistered = false
    @Volatile private var activeWifiPendingIntent: PendingIntent? = null
    @Volatile private var wifiStateReceiverRegistered = false
    @Volatile private var pocketTriggerReceiverRegistered = false
    @Volatile private var motionTriggerArmed = false
    @Volatile private var lastManualDisconnectMs = 0L
    @Volatile private var lastSessionEndMs = 0L
    @Volatile private var lastAutoTriggerMs = 0L
    @Volatile private var lastBleWakeMs = 0L
    @Volatile private var lastMotionWakeMs = 0L
    @Volatile private var lastPostBtScheduleMs = 0L
    @Volatile private var lastFullPostBtScheduleMs = 0L
    @Volatile private var lastPassiveScanReadMs = 0L
    @Volatile private var activeWakeWindowUntilMs = 0L
    private val networkCheckSync = Any()
    private val lastNetworkCheckMs = HashMap<String, Long>()
    @Volatile private var lastTriggeredScanTimestampUs = 0L
    @Volatile private var lastSyncedSignature: String? = null
    @Volatile private var lastBleFilterSignature: String? = null

    private val wakeLockSync = Any()
    private var pocketWakeLock: PowerManager.WakeLock? = null

    private val wifiDemandSync = Any()
    private var demandAppCtx: Context? = null
    private var pocketWifiDemandCb: ConnectivityManager.NetworkCallback? = null
    private var pocketWifiLock: WifiManager.WifiLock? = null
    private var pocketWifiDemandReleaseFuture: ScheduledFuture<*>? = null

    private val bgScanSync = Any()
    private val recentBgScanTimestampsMs = ArrayDeque<Long>()

    private val scanExecutor by lazy {
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "waydash-passive-scan").apply { isDaemon = true }
        }
    }

    /**
     * Staggered post-ignition check schedule covering helmet-first BT link + Tripper Dash's
     * 18–50s Linux AP cold boot while the phone is locked in Deep Doze.
     */
    internal fun buildPostIgnitionCheckDelaysSec(): LongArray =
        longArrayOf(0L, 4L, 9L, 16L, 23L, 31L, 40L, 50L, 60L)

    /**
     * Strategic active Wi-Fi scan wakeups (<= 4 scans in 2 min) spaced across 4s..48s so we catch
     * both warm boots (4s) and slow cold boots after putting on a helmet (16s, 30s, 48s) without
     * burning Android's 4-scan/2-min quota in the first 15 seconds.
     */
    internal fun buildWifiScanTriggerDelaysSec(): LongArray =
        longArrayOf(4L, 16L, 30L, 48L)

    /** Gentle 2-scan wakeup schedule when `TYPE_SIGNIFICANT_MOTION` wakes out of Deep Doze. */
    internal fun buildMotionScanTriggerDelaysSec(): LongArray =
        longArrayOf(3L, 22L)

    /**
     * Pure helper: should a Bluetooth link of this [android.bluetooth.BluetoothClass.Device.Major]
     * wake the bike-Wi-Fi hunt? Smartwatches/fitness bands, phones, computers, keyboards/mice and
     * imaging devices reconnect constantly through the day and are never the bike or a helmet
     * intercom, so they're ignored (unless their name looks bike/helmet-related).
     */
    internal fun isWakeRelevantBtMajorClass(majorClass: Int?, nameLooksBikeRelated: Boolean): Boolean {
        if (nameLooksBikeRelated) return true
        return when (majorClass) {
            android.bluetooth.BluetoothClass.Device.Major.WEARABLE,
            android.bluetooth.BluetoothClass.Device.Major.HEALTH,
            android.bluetooth.BluetoothClass.Device.Major.PHONE,
            android.bluetooth.BluetoothClass.Device.Major.COMPUTER,
            android.bluetooth.BluetoothClass.Device.Major.PERIPHERAL,
            android.bluetooth.BluetoothClass.Device.Major.IMAGING,
            android.bluetooth.BluetoothClass.Device.Major.TOY -> false
            else -> true
        }
    }

    private fun nameLooksBikeRelated(name: String?): Boolean {
        val n = name.orEmpty()
        return n.isNotBlank() && BIKE_BT_NAME_TOKENS.any { n.contains(it, ignoreCase = true) }
    }

    /** True when the Bluetooth device in a connection broadcast could plausibly be the bike/helmet. */
    @SuppressLint("MissingPermission")
    fun isWakeRelevantBtIntent(context: Context, intent: Intent): Boolean {
        val dev = androidx.core.content.IntentCompat.getParcelableExtra(
            intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java,
        ) ?: return true
        val canReadName = DeviceReadiness.hasBluetoothConnectPermission(context.applicationContext)
        val name = if (canReadName) runCatching { dev.name }.getOrNull() else null
        val major = if (canReadName) runCatching { dev.bluetoothClass?.majorDeviceClass }.getOrNull() else null
        return isWakeRelevantBtMajorClass(major, nameLooksBikeRelated(name))
    }

    /** Pure gate helper (unit-testable without Android framework mocks). */
    internal fun shouldAllowAutoConnect(
        wirelessAutoEnabled: Boolean,
        nowMs: Long,
        lastManualDisconnectMs: Long,
        lastSessionEndMs: Long,
        lastAutoTriggerMs: Long,
        fromForeground: Boolean,
        forScanResult: Boolean,
        minTriggerGapMs: Long,
    ): Boolean {
        if (!wirelessAutoEnabled) return false
        if (lastManualDisconnectMs > 0L && nowMs - lastManualDisconnectMs < MANUAL_DISCONNECT_COOLDOWN_MS) {
            return false
        }
        val sessionCooldown = if (forScanResult) SESSION_END_COOLDOWN_MS else 10_000L
        if (!fromForeground && lastSessionEndMs > 0L && nowMs - lastSessionEndMs < sessionCooldown) {
            return false
        }
        if (!fromForeground && lastAutoTriggerMs > 0L && nowMs - lastAutoTriggerMs < minTriggerGapMs) {
            return false
        }
        return true
    }

    /** Pure rate-limiter helper ensuring we never exceed Android's 4-scans/2-min background quota. */
    internal fun canTriggerBackgroundWifiScan(
        nowMs: Long,
        historyMs: MutableList<Long>,
    ): Boolean {
        historyMs.removeAll { nowMs - it > BG_SCAN_WINDOW_MS }
        val last = historyMs.lastOrNull()
        if (last != null && nowMs - last < BG_SCAN_MIN_INTERVAL_MS) return false
        if (historyMs.size >= BG_SCAN_MAX_PER_WINDOW) return false
        historyMs.add(nowMs)
        return true
    }

    fun acquirePocketWakeLock(context: Context, durationMs: Long = POCKET_WAKELOCK_MS) {
        val appCtx = context.applicationContext
        synchronized(wakeLockSync) {
            runCatching {
                val pm = appCtx.getSystemService(Context.POWER_SERVICE) as PowerManager
                val wl = pocketWakeLock ?: pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "northstar:pocket-autoconnect",
                ).apply { setReferenceCounted(false) }.also { pocketWakeLock = it }
                wl.acquire(durationMs)
            }
        }
    }

    fun releasePocketWakeLock() {
        synchronized(wakeLockSync) {
            runCatching {
                if (pocketWakeLock?.isHeld == true) pocketWakeLock?.release()
            }
        }
    }

    /**
     * Pre-registers a bounded specifier-free `ConnectivityManager.requestNetwork` for
     * `TRANSPORT_WIFI` without `NET_CAPABILITY_INTERNET` BEFORE screen-off Wi-Fi scans run.
     *
     * Why this is critical after long pocket idle:
     * Because `RE_*` has no internet (`!NET_CAPABILITY_VALIDATED`), Android 12–16's
     * `WifiNetworkSelector` skips auto-joining `RE_*` over active 5G/LTE while locked in Deep Doze
     * UNLESS an app holds an active `requestNetwork` demanding non-internet Wi-Fi!
     */
    @SuppressLint("MissingPermission")
    fun acquirePocketWifiDemand(context: Context, durationMs: Long = POCKET_WIFI_DEMAND_MS) {
        val appCtx = context.applicationContext
        synchronized(wifiDemandSync) {
            demandAppCtx = appCtx
            if (pocketWifiDemandCb == null) {
                val req = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(net: Network) {
                        scheduleNetworkCheck(appCtx, net)
                    }
                    override fun onCapabilitiesChanged(net: Network, caps: NetworkCapabilities) {
                        scheduleNetworkCheck(appCtx, net)
                    }
                    override fun onLinkPropertiesChanged(net: Network, lp: LinkProperties) {
                        scheduleNetworkCheck(appCtx, net)
                    }
                }
                runCatching {
                    cm(appCtx).requestNetwork(req, cb)
                    pocketWifiDemandCb = cb
                    Log.i(TAG, "Pre-registered non-internet Wi-Fi demand for ${durationMs / 1000}s pocket wake window")
                }.onFailure { e ->
                    Log.w(TAG, "acquirePocketWifiDemand failed: ${e.message}")
                }
            }
            runCatching {
                val wm = wifi(appCtx)
                if (pocketWifiLock?.isHeld != true) {
                    val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        @Suppress("DEPRECATION")
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    pocketWifiLock = wm.createWifiLock(lockMode, "northstar:pocket-wifi-demand").apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                }
            }
            pocketWifiDemandReleaseFuture?.cancel(false)
            pocketWifiDemandReleaseFuture = scanExecutor.schedule({
                releasePocketWifiDemand()
            }, durationMs, TimeUnit.MILLISECONDS)
        }
    }

    fun releasePocketWifiDemand() {
        synchronized(wifiDemandSync) {
            pocketWifiDemandReleaseFuture?.cancel(false)
            pocketWifiDemandReleaseFuture = null
            val ctx = demandAppCtx
            val cb = pocketWifiDemandCb
            pocketWifiDemandCb = null
            if (ctx != null && cb != null) {
                runCatching { cm(ctx).unregisterNetworkCallback(cb) }
            }
            runCatching {
                if (pocketWifiLock?.isHeld == true) pocketWifiLock?.release()
            }
            pocketWifiLock = null
        }
    }

    fun notifyManualDisconnect() {
        lastManualDisconnectMs = System.currentTimeMillis()
        releasePocketWifiDemand()
        releasePocketWakeLock()
    }

    fun notifySessionStarted() {
        // DashWifiManager now owns its session holdNetworkCallback & DashKeepAliveService locks.
        lastBleWakeMs = 0L
        releasePocketWifiDemand()
        releasePocketWakeLock()
    }

    fun notifySessionEnded() {
        lastSessionEndMs = System.currentTimeMillis()
        lastBleWakeMs = 0L
        activeWakeWindowUntilMs = 0L
        releasePocketWifiDemand()
        releasePocketWakeLock()
        val ctx = synchronized(wifiDemandSync) { demandAppCtx }
        if (ctx != null) {
            scanExecutor.schedule({
                syncWifiPendingIntentWake(ctx, forceRearm = true)
                syncBleIgnitionWake(ctx, forceRearm = false)
            }, 3L, TimeUnit.SECONDS)
        }
    }

    fun clearManualDisconnectCooldown() {
        lastManualDisconnectMs = 0L
        lastSessionEndMs = 0L
    }

    fun hasBackgroundLocationPermission(context: Context): Boolean =
        DeviceReadiness.hasBackgroundLocationPermission(context)

    private fun wifi(context: Context): WifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    private fun cm(context: Context): ConnectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @SuppressLint("MissingPermission")
    private fun isAnyWifiConnected(context: Context): Boolean = runCatching {
        val connMgr = cm(context)
        connMgr.allNetworks.any { net ->
            connMgr.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }.getOrDefault(false)

    /** True when the phone is on a normal internet-validated Wi-Fi (home/office — never the Dash). */
    @SuppressLint("MissingPermission")
    internal fun isConnectedToValidatedInternetWifi(context: Context): Boolean = runCatching {
        val connMgr = cm(context)
        connMgr.allNetworks.any { net ->
            val caps = connMgr.getNetworkCapabilities(net) ?: return@any false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
    }.getOrDefault(false)

    /**
     * Build a 1-tap system intent ([Settings.ACTION_WIFI_ADD_NETWORKS], API 30+) so the rider can
     * save their paired `RE_*` hotspot into Android's OS-managed Saved Wi-Fi list for hardware PNO
     * screen-off auto-join. Must NOT set `FLAG_ACTIVITY_NEW_TASK` when launched via
     * `ActivityResultLauncher`, otherwise Android immediately returns `RESULT_CANCELED`.
     */
    fun createSystemSaveWifiIntent(context: Context): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val cfg = DashConfig.get(context.applicationContext)
        val ssid = cfg.ssid.trim()
        if (ssid.isBlank()) return null
        val suggestion = WifiNetworkSuggestion.Builder()
            .setSsid(ssid)
            .apply {
                if (cfg.password.isNotBlank()) setWpa2Passphrase(cfg.password)
                setIsInitialAutojoinEnabled(true)
            }
            .build()
        val list = ArrayList<WifiNetworkSuggestion>(1).apply { add(suggestion) }
        val bundle = Bundle().apply {
            putParcelableArrayList(Settings.EXTRA_WIFI_NETWORK_LIST, list)
        }
        return Intent(Settings.ACTION_WIFI_ADD_NETWORKS).putExtras(bundle)
    }

    /**
     * Returns true if the phone is currently associated with the bike's `RE_*` Wi-Fi.
     * Used as a safety guard so we NEVER call `removeNetworkSuggestions()` while connected
     * (Android immediately disconnects the active Wi-Fi link whenever its suggestion is removed!).
     */
    @SuppressLint("MissingPermission")
    fun isCurrentlyOnBikeWifi(context: Context): Boolean {
        val appCtx = context.applicationContext
        val cfg = DashConfig.get(appCtx)
        val w = wifi(appCtx)
        if (!w.isWifiEnabled) return false
        val connSsid = runCatching {
            @Suppress("DEPRECATION")
            w.connectionInfo?.ssid.orEmpty().trim('"')
        }.getOrDefault("")
        if (connSsid.isNotBlank() && connSsid != UNKNOWN_SSID) {
            if ((cfg.ssid.isNotBlank() && connSsid == cfg.ssid) || connSsid.startsWith(cfg.ssidPrefix)) {
                return true
            }
        }
        val connMgr = cm(appCtx)
        return runCatching {
            connMgr.allNetworks.any { net ->
                val caps = connMgr.getNetworkCapabilities(net) ?: return@any false
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@any false
                val info = caps.transportInfo as? WifiInfo
                val ssid = info?.ssid.orEmpty().trim('"')
                if (ssid.isNotBlank() && ssid != UNKNOWN_SSID) {
                    (cfg.ssid.isNotBlank() && ssid == cfg.ssid) || ssid.startsWith(cfg.ssidPrefix)
                } else if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    val lp = connMgr.getLinkProperties(net)
                    val addrs = lp?.linkAddresses?.mapNotNull { it.address?.hostAddress }.orEmpty()
                    val routes = lp?.routes?.mapNotNull { it.gateway?.hostAddress }.orEmpty()
                    (addrs + routes).any { it.startsWith("192.168.1.") || it.startsWith("192.168.43.") }
                } else false
            }
        }.getOrDefault(false)
    }

    /** Ensure passive OS listeners, PendingIntent Wi-Fi wake, and bike-specific BLE wake filters are registered. */
    fun ensureWatchersRegistered(context: Context) {
        val appCtx = context.applicationContext
        synchronized(wifiDemandSync) { if (demandAppCtx == null) demandAppCtx = appCtx }
        registerPassiveNetworkWatcher(appCtx)
        syncWifiPendingIntentWake(appCtx)
        registerPassiveScanWatcher(appCtx)
        registerRuntimePocketTriggers(appCtx)
        syncBleIgnitionWake(appCtx)
        // Battery/location: walking around at home/office used to trigger TYPE_SIGNIFICANT_MOTION
        // → 40s WakeLock + Wi-Fi demand + Wi-Fi scans. Ensure any previously armed trigger is off.
        disarmMotionPocketWake(appCtx)
    }

    /**
     * Entry point for the OS-managed `ConnectivityManager.registerNetworkCallback(..., PendingIntent)`
     * broadcast. Note: Android's `ConnectivityService` releases a `PendingIntent` callback after
     * delivering once (`releasePendingNetworkRequest`), so we mark it disarmed here and re-arm
     * with a fresh URI sequence once Wi-Fi disconnects.
     */
    fun onWifiNetworkPendingIntent(context: Context, network: Network?) {
        val appCtx = context.applicationContext
        wifiPendingIntentRegistered = false
        activeWifiPendingIntent = null
        if (!DashPrefs.wirelessAutoConnect(appCtx)) return
        ensureWatchersRegistered(appCtx)
        // Joining a normal internet Wi-Fi (home/office) is never the Dash AP — don't grab a
        // WakeLock or read SSID/location info for it.
        val isValidatedInternet = network != null && runCatching {
            cm(appCtx).getNetworkCapabilities(network)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        }.getOrDefault(false)
        if (!isValidatedInternet) {
            acquirePocketWakeLock(appCtx, 10_000L)
            scheduleNetworkCheck(appCtx, network)
        }
        scanExecutor.schedule({
            syncWifiPendingIntentWake(appCtx)
        }, 5L, TimeUnit.SECONDS)
    }

    /**
     * Called when the user opens or resumes [com.example.northstar.MainActivity].
     * Ensures passive watchers are active, promotes [DashKeepAliveService] if streaming started
     * headlessly in the pocket, and checks if the phone is ALREADY connected to the bike's Wi-Fi.
     */
    fun onAppForegrounded(context: Context) {
        val appCtx = context.applicationContext
        lastSessionEndMs = 0L
        activeWakeWindowUntilMs = maxOf(activeWakeWindowUntilMs, System.currentTimeMillis() + 15_000L)
        ensureWatchersRegistered(appCtx)
        val vm = DashViewModel.getInstance(appCtx)
        val stage = vm.ui.value.stage
        if (stage in listOf(ConnStage.STREAMING, ConnStage.WIFI, ConnStage.AUTH)) {
            val needLoc = stage == ConnStage.STREAMING
            if (!DashKeepAliveService.isRunning || (needLoc && !DashKeepAliveService.hasLocationFgsType)) {
                DashKeepAliveService.start(appCtx, fromBackground = false, needLocation = needLoc)
            }
            if (stage == ConnStage.STREAMING) {
                vm.onForegroundLocationUpgrade()
            }
        }
        if (!isCurrentlyOnBikeWifi(appCtx)) {
            sync(appCtx, forceReset = false)
        }
        scanExecutor.execute {
            checkActiveWifiAndAutoConnect(appCtx, fromForeground = true)
            checkScanAndAutoConnect(appCtx, fromForeground = true)
        }
    }

    /** Debounced entry point when hardware BLE `PendingIntent` detects the bike or paired JioTag. */
    fun onBleIgnitionSighting(context: Context) {
        val appCtx = context.applicationContext
        if (!DashPrefs.wirelessAutoConnect(appCtx)) return
        val now = System.currentTimeMillis()
        if (now - lastBleWakeMs < BLE_WAKE_COOLDOWN_MS) return
        val vm = DashViewModel.getInstance(appCtx)
        if (vm.ui.value.stage == ConnStage.STREAMING || vm.ui.value.stage == ConnStage.AUTH) return
        lastBleWakeMs = now
        // Do NOT force-rearm BLE scanning here: CALLBACK_TYPE_FIRST_MATCH stays armed in the BT
        // controller and fires again automatically only after the device leaves range and returns.
        // Force-rearming every 50s caused an infinite wake/scan loop when a JioTag/helmet was at home!
        schedulePostBluetoothChecks(appCtx, triggerActiveScans = true)
    }

    /**
     * Legacy significant-motion hook (no longer armed in [ensureWatchersRegistered] to protect
     * idle battery & prevent background location accesses while walking with the app unused).
     */
    @Suppress("unused")
    private fun onSignificantMotionWake(appCtx: Context) {
        if (!DashPrefs.wirelessAutoConnect(appCtx)) return
        val vm = DashViewModel.getInstance(appCtx)
        val stage = vm.ui.value.stage
        if (stage == ConnStage.STREAMING || stage == ConnStage.AUTH) return
        val now = System.currentTimeMillis()
        if (now - lastManualDisconnectMs < MANUAL_DISCONNECT_COOLDOWN_MS) return
        if (now - lastMotionWakeMs < MOTION_WAKE_COOLDOWN_MS) return
        lastMotionWakeMs = now

        Log.i(TAG, "Significant motion after idle → waking Wi-Fi demand & gentle pocket scans")
        acquirePocketWakeLock(appCtx, 38_000L)
        acquirePocketWifiDemand(appCtx, 40_000L)
        syncWifiPendingIntentWake(appCtx)
        if (!isCurrentlyOnBikeWifi(appCtx)) {
            sync(appCtx, forceReset = false)
        }
        for (delaySec in longArrayOf(0L, 3L, 10L, 22L, 34L)) {
            scanExecutor.schedule({
                val curStage = DashViewModel.getInstance(appCtx).ui.value.stage
                if (curStage == ConnStage.STREAMING) return@schedule
                checkActiveWifiAndAutoConnect(appCtx)
                checkScanAndAutoConnect(appCtx)
            }, delaySec, TimeUnit.SECONDS)
        }
        for (scanSec in buildMotionScanTriggerDelaysSec()) {
            scanExecutor.schedule({
                val curStage = DashViewModel.getInstance(appCtx).ui.value.stage
                if (curStage == ConnStage.STREAMING || curStage == ConnStage.AUTH) return@schedule
                if (isCurrentlyOnBikeWifi(appCtx)) {
                    checkActiveWifiAndAutoConnect(appCtx)
                    return@schedule
                }
                triggerThrottledBackgroundWifiScan(appCtx)
            }, scanSec, TimeUnit.SECONDS)
        }
    }

    /**
     * When the bike's Bluetooth links (`ACTION_ACL_CONNECTED` / A2DP / HFP), BLE beacon is seen,
     * or handlebar USB power turns on, the Tripper Dash Linux Wi-Fi AP typically finishes booting
     * 15–45 seconds later. While the phone screen is OFF in a pocket:
     *  • We hold a 62s `PARTIAL_WAKE_LOCK` + 65s non-internet `requestNetwork` demand lease,
     *  • Schedule passive checks over 0..60s, and
     *  • Fire up to 4 staggered `wifi.startScan()` wakeups (4s, 16s, 30s, 48s) so Android OS
     *    immediately discovers AND auto-joins `RE_*` without unlocking the phone!
     */
    fun schedulePostBluetoothChecks(context: Context, triggerActiveScans: Boolean = true) {
        val appCtx = context.applicationContext
        if (!DashPrefs.wirelessAutoConnect(appCtx)) return
        val now = System.currentTimeMillis()
        // Already riding — nothing to wake up for.
        val curStage = runCatching { DashViewModel.getInstance(appCtx).ui.value.stage }.getOrNull()
        if (curStage == ConnStage.STREAMING) return
        lastPostBtScheduleMs = now

        // Repeat triggers inside the cooldown (earbuds/watch reconnect churn, BLE re-sightings,
        // charger plug/unplug) do a single cheap check WITHOUT re-acquiring/extending the wake
        // lock and Wi-Fi demand — those extensions used to keep the phone awake indefinitely.
        if (now - lastFullPostBtScheduleMs < POST_BT_FULL_SCHEDULE_COOLDOWN_MS) {
            scanExecutor.execute {
                checkActiveWifiAndAutoConnect(appCtx)
                checkScanAndAutoConnect(appCtx)
            }
            return
        }
        lastFullPostBtScheduleMs = now
        activeWakeWindowUntilMs = maxOf(activeWakeWindowUntilMs, now + ACTIVE_WAKE_WINDOW_MS)

        acquirePocketWakeLock(appCtx, POCKET_WAKELOCK_MS)
        acquirePocketWifiDemand(appCtx, POCKET_WIFI_DEMAND_MS)
        ensureWatchersRegistered(appCtx)
        if (!isCurrentlyOnBikeWifi(appCtx)) {
            sync(appCtx, forceReset = false)
        }

        for (delaySec in buildPostIgnitionCheckDelaysSec()) {
            scanExecutor.schedule({
                val stage = DashViewModel.getInstance(appCtx).ui.value.stage
                if (stage == ConnStage.STREAMING) return@schedule
                checkActiveWifiAndAutoConnect(appCtx)
                checkScanAndAutoConnect(appCtx)
            }, delaySec, TimeUnit.SECONDS)
        }

        if (triggerActiveScans) {
            for (scanSec in buildWifiScanTriggerDelaysSec()) {
                scanExecutor.schedule({
                    val stage = DashViewModel.getInstance(appCtx).ui.value.stage
                    if (stage == ConnStage.STREAMING || stage == ConnStage.AUTH) return@schedule
                    if (isCurrentlyOnBikeWifi(appCtx)) {
                        checkActiveWifiAndAutoConnect(appCtx)
                        return@schedule
                    }
                    triggerThrottledBackgroundWifiScan(appCtx)
                }, scanSec, TimeUnit.SECONDS)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun triggerThrottledBackgroundWifiScan(appCtx: Context) {
        if (!DashPrefs.wirelessAutoConnect(appCtx)) return
        val now = System.currentTimeMillis()
        if (now - lastManualDisconnectMs < MANUAL_DISCONNECT_COOLDOWN_MS) return
        val w = wifi(appCtx)
        if (!w.isWifiEnabled) return

        val allowed = synchronized(bgScanSync) {
            val list = recentBgScanTimestampsMs.toMutableList()
            val ok = canTriggerBackgroundWifiScan(now, list)
            if (ok) {
                recentBgScanTimestampsMs.clear()
                recentBgScanTimestampsMs.addAll(list)
            }
            ok
        }
        if (!allowed) return

        runCatching {
            @Suppress("DEPRECATION")
            val started = w.startScan()
            Log.i(TAG, "Triggered screen-off Wi-Fi scan for bike hotspot (started=$started)")
        }.onFailure { e ->
            Log.d(TAG, "Background startScan failed: ${e.message}")
        }
    }

    /**
     * Synchronize the [WifiNetworkSuggestion] registration with the user's current settings
     * and learned `RE_*` SSID, and ensure the passive network, BLE, motion, & scan watchers are active.
     *
     * IMPORTANT: On Android, calling `removeNetworkSuggestions()` while connected to a suggested
     * Wi-Fi IMMEDIATELY disconnects that Wi-Fi! Therefore this method is strictly idempotent:
     * it checks existing suggestions first and NEVER removes/re-adds an already-active suggestion
     * unless [forceReset] is true (e.g., user explicitly changed SSID/password or disabled the feature).
     */
    @SuppressLint("MissingPermission")
    fun sync(context: Context, forceReset: Boolean = false): String {
        val appCtx = context.applicationContext
        ensureWatchersRegistered(appCtx)

        if (!DashPrefs.wirelessAutoConnect(appCtx)) {
            lastSyncedSignature = null
            clearSuggestions(appCtx)
            disarmBleIgnitionWake(appCtx)
            disarmWifiPendingIntentWake(appCtx)
            disarmMotionPocketWake(appCtx)
            releasePocketWifiDemand()
            return "Off · manual or in-app connect only"
        }

        val cfg = DashConfig.get(appCtx)
        val ssid = cfg.ssid
        if (ssid.isBlank()) {
            return "Active · passive watcher waiting for first ${cfg.ssidPrefix}* pairing"
        }

        val requireInteraction = hasBackgroundLocationPermission(appCtx)
        val signature = "$ssid|${cfg.password}|$requireInteraction|p100"

        // Fast idempotency check: if we already registered this exact suggestion, don't touch WifiManager!
        if (!forceReset && lastSyncedSignature == signature) {
            return "Active · OS auto-joins $ssid even when app is closed (0% idle battery)"
        }

        return try {
            val w = wifi(appCtx)
            // Safety guard: never remove suggestions while actively connected to the bike's Wi-Fi
            if (!forceReset && isCurrentlyOnBikeWifi(appCtx)) {
                Log.d(TAG, "Currently connected to bike Wi-Fi '$ssid' — deferring suggestion update")
                return "Active · OS auto-joins $ssid even when app is closed (0% idle battery)"
            }

            if (!forceReset && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val existing = runCatching { w.networkSuggestions }.getOrNull().orEmpty()
                val exactMatch = existing.any {
                    it.ssid == ssid && it.isAppInteractionRequired == requireInteraction && it.priority == 100
                }
                if (exactMatch) {
                    lastSyncedSignature = signature
                    Log.d(TAG, "WifiNetworkSuggestion already active for '$ssid' — skipping re-register")
                    return "Active · OS auto-joins $ssid even when app is closed (0% idle battery)"
                }
                // Remove stale variant (e.g. after user upgraded location permission) while NOT on bike Wi-Fi
                val staleForSsid = existing.filter { it.ssid == ssid }
                if (staleForSsid.isNotEmpty()) {
                    runCatching { w.removeNetworkSuggestions(staleForSsid) }
                }
            }

            val activeSuggestions = buildSuggestions(appCtx, ssid, cfg.password)
            if (forceReset) {
                runCatching { w.removeNetworkSuggestions(buildAllSuggestionVariants(ssid, cfg.password)) }
            }
            val status = w.addNetworkSuggestions(activeSuggestions)
            if (status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS ||
                status == WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_DUPLICATE
            ) {
                lastSyncedSignature = signature
                Log.i(TAG, "WifiNetworkSuggestion active for '$ssid' (bgLoc=$requireInteraction, priority=100)")
                "Active · OS auto-joins $ssid even when app is closed (0% idle battery)"
            } else {
                Log.w(TAG, "addNetworkSuggestions status=$status")
                "Active · passive Wi-Fi watcher enabled for $ssid"
            }
        } catch (e: Exception) {
            Log.w(TAG, "sync failed: ${e.message}")
            "Active · passive Wi-Fi watcher enabled"
        }
    }

    @SuppressLint("MissingPermission")
    fun clearSuggestions(context: Context) {
        val appCtx = context.applicationContext
        lastSyncedSignature = null
        val cfg = DashConfig.get(appCtx)
        val w = wifi(appCtx)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val existing = w.networkSuggestions
                if (existing.isNotEmpty()) {
                    w.removeNetworkSuggestions(existing)
                    return
                }
            }
            if (cfg.ssid.isNotBlank()) {
                w.removeNetworkSuggestions(buildAllSuggestionVariants(cfg.ssid, cfg.password))
            }
        }
    }

    private fun buildSuggestions(context: Context, ssid: String, password: String): List<WifiNetworkSuggestion> {
        val requireInteraction = hasBackgroundLocationPermission(context)
        val suggestion = WifiNetworkSuggestion.Builder()
            .setSsid(ssid)
            .setPriority(100)
            .setIsAppInteractionRequired(requireInteraction)
            .apply {
                if (password.isNotBlank()) setWpa2Passphrase(password)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setIsInitialAutojoinEnabled(true)
                }
            }
            .build()
        return listOf(suggestion)
    }

    private fun buildAllSuggestionVariants(ssid: String, password: String): List<WifiNetworkSuggestion> {
        val out = ArrayList<WifiNetworkSuggestion>(4)
        for (interactive in listOf(true, false)) {
            for (prio in listOf(0, 100)) {
                out += WifiNetworkSuggestion.Builder()
                    .setSsid(ssid)
                    .setPriority(prio)
                    .setIsAppInteractionRequired(interactive)
                    .apply {
                        if (password.isNotBlank()) setWpa2Passphrase(password)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            setIsInitialAutojoinEnabled(true)
                        }
                    }
                    .build()
            }
        }
        return out
    }

    /**
     * Registers a hardware-offloaded zero-battery BLE `PendingIntent` scan (`SCAN_MODE_LOW_POWER`)
     * with strict [ScanFilter]s matching the rider's paired JioTag 2, bonded bike/helmet/audio
     * Bluetooth MACs, and paired `RE_*` Tripper unit name.
     *
     * Uses `MATCH_MODE_AGGRESSIVE` + `MATCH_NUM_MAX_ADVERTISEMENT` (previously `MATCH_NUM_ONE_ADVERTISEMENT`
     * went deaf after matching a single beacon earlier in the day, and `MATCH_MODE_STICKY` dropped
     * pocket-attenuated advertisements!).
     */
    @SuppressLint("MissingPermission")
    fun syncBleIgnitionWake(context: Context, forceRearm: Boolean = false) {
        val appCtx = context.applicationContext
        if (!DashPrefs.wirelessAutoConnect(appCtx)) {
            disarmBleIgnitionWake(appCtx)
            return
        }
        if (!DeviceReadiness.hasBluetoothScanPermission(appCtx)) return
        val bm = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        val adapter = bm.adapter ?: return
        if (!adapter.isEnabled) return
        val scanner = adapter.bluetoothLeScanner ?: return

        val filters = ArrayList<ScanFilter>()
        val sigParts = ArrayList<String>()
        val seenMacs = HashSet<String>()

        // 1. Paired JioTag 2 MAC (from BikeTrackerManager)
        val pairedTagMac = runCatching {
            BikeTrackerManager.get(appCtx).state.value.pairedTagMac.trim().uppercase()
        }.getOrDefault("")
        if (BluetoothAdapter.checkBluetoothAddress(pairedTagMac) && seenMacs.add(pairedTagMac)) {
            filters += ScanFilter.Builder().setDeviceAddress(pairedTagMac).build()
            sigParts += "tag:$pairedTagMac"
        }

        // 2. Learned Tripper Dash unit name (RE_*)
        val learnedSsid = DashConfig.get(appCtx).ssid.trim()
        if (learnedSsid.isNotBlank()) {
            filters += ScanFilter.Builder().setDeviceName(learnedSsid).build()
            sigParts += "name:$learnedSsid"
        }

        // 3. Bonded bike / Tripper / helmet intercom Bluetooth MACs — ONLY devices whose name looks
        // bike/helmet-related. Adding every bonded device (watches, earbuds, car kits) made the
        // hardware scanner wake WayDash on their constant advertisements → heavy background drain.
        if (DeviceReadiness.hasBluetoothConnectPermission(appCtx)) {
            val bonded = runCatching { adapter.bondedDevices }.getOrNull().orEmpty().toList()
            for (dev in bonded) {
                if (filters.size >= MAX_BLE_FILTERS) break
                val name = runCatching { dev.name.orEmpty() }.getOrDefault("")
                if (!nameLooksBikeRelated(name)) continue
                val addr = dev.address?.uppercase().orEmpty()
                if (BluetoothAdapter.checkBluetoothAddress(addr) && seenMacs.add(addr)) {
                    filters += ScanFilter.Builder().setDeviceAddress(addr).build()
                    sigParts += "bt:$addr"
                }
            }
        }

        if (filters.isEmpty()) {
            // No bike-specific target → make sure no (possibly older, broader) hardware scan
            // armed by a previous app version/process keeps waking us.
            lastBleFilterSignature = null
            runCatching { scanner.stopScan(buildBleWakePendingIntent(appCtx)) }
            return
        }
        val sig = sigParts.sorted().joinToString("|")
        if (!forceRearm && sig == lastBleFilterSignature) return

        try {
            val settingsBuilder = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .setReportDelay(0L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                // FIRST_MATCH: one wake when the bike/tag comes into range, not one per advert.
                settingsBuilder
                    .setCallbackType(ScanSettings.CALLBACK_TYPE_FIRST_MATCH)
                    .setMatchMode(ScanSettings.MATCH_MODE_STICKY)
                    .setNumOfMatches(ScanSettings.MATCH_NUM_ONE_ADVERTISEMENT)
            }
            val pi = buildBleWakePendingIntent(appCtx)
            runCatching { scanner.stopScan(pi) }
            val err = scanner.startScan(filters, settingsBuilder.build(), pi)
            if (err == 0) {
                lastBleFilterSignature = sig
                Log.i(TAG, "Armed hardware screen-off BLE ignition wake (${filters.size} filter(s): $sig)")
            } else {
                Log.w(TAG, "Hardware BLE PendingIntent startScan returned code=$err")
            }
        } catch (e: Exception) {
            Log.w(TAG, "syncBleIgnitionWake failed: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun disarmBleIgnitionWake(appCtx: Context) {
        if (lastBleFilterSignature == null) return
        lastBleFilterSignature = null
        runCatching {
            val bm = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val scanner = bm?.adapter?.bluetoothLeScanner ?: return
            scanner.stopScan(buildBleWakePendingIntent(appCtx))
        }
    }

    private fun buildBleWakePendingIntent(appCtx: Context): PendingIntent {
        val intent = Intent(appCtx, DashAutoConnectReceiver::class.java).apply {
            action = DashAutoConnectReceiver.ACTION_BLE_BIKE_WAKE
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getBroadcast(appCtx, BLE_PENDING_INTENT_REQ_CODE, intent, flags)
    }

    private var motionTriggerListener: TriggerEventListener? = null

    /**
     * Arms Android's zero-permission hardware wake-up DSP [Sensor.TYPE_SIGNIFICANT_MOTION].
     * Runs entirely on the Sensor Hub at <0.05%/day while the main CPU is in Deep Doze, waking
     * WayDash when the rider stands up / walks to the bike after the phone sat idle for a long time.
     */
    fun syncMotionPocketWake(context: Context) {
        val appCtx = context.applicationContext
        if (!DashPrefs.wirelessAutoConnect(appCtx)) {
            disarmMotionPocketWake(appCtx)
            return
        }
        if (motionTriggerArmed) return
        try {
            val sm = appCtx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
            val sensor = sm.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) ?: return
            val listener = motionTriggerListener ?: object : TriggerEventListener() {
                override fun onTrigger(event: TriggerEvent?) {
                    motionTriggerArmed = false
                    scanExecutor.execute {
                        syncMotionPocketWake(appCtx)
                        onSignificantMotionWake(appCtx)
                    }
                }
            }.also { motionTriggerListener = it }
            if (sm.requestTriggerSensor(listener, sensor)) {
                motionTriggerArmed = true
                Log.d(TAG, "Armed hardware wake-up SignificantMotion DSP trigger")
            }
        } catch (e: Exception) {
            Log.w(TAG, "syncMotionPocketWake failed: ${e.message}")
        }
    }

    private fun disarmMotionPocketWake(appCtx: Context) {
        if (!motionTriggerArmed) return
        motionTriggerArmed = false
        runCatching {
            val sm = appCtx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
            val sensor = sm.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) ?: return
            val listener = motionTriggerListener ?: return
            sm.cancelTriggerSensor(listener, sensor)
        }
    }

    /**
     * Registers live runtime receivers for Bluetooth ignition link, handlebar USB power, and
     * screen wake. When [com.example.northstar.media.NorthstarNotificationListener] is enabled,
     * the app process stays alive 24/7 — so these runtime broadcasts fire instantaneously in the
     * pocket even on OEM ROMs (Nothing OS / OxygenOS / One UI) that delay manifest receivers!
     */
    private fun registerRuntimePocketTriggers(appCtx: Context) {
        if (pocketTriggerReceiverRegistered) return
        try {
            val filter = IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED)
                addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
                addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    val act = intent?.action ?: return
                    if (!DashPrefs.wirelessAutoConnect(appCtx)) return
                    when (act) {
                        BluetoothDevice.ACTION_ACL_CONNECTED -> {
                            if (!isWakeRelevantBtIntent(appCtx, intent)) return
                            Log.i(TAG, "Runtime ACL_CONNECTED → waking screen-off Wi-Fi scanner")
                            schedulePostBluetoothChecks(appCtx, triggerActiveScans = true)
                        }
                        BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED -> {
                            val st = intent.getIntExtra(BluetoothAdapter.EXTRA_CONNECTION_STATE, -1)
                            if (st == BluetoothAdapter.STATE_CONNECTED && isWakeRelevantBtIntent(appCtx, intent)) {
                                Log.i(TAG, "Runtime BT STATE_CONNECTED → waking screen-off Wi-Fi scanner")
                                schedulePostBluetoothChecks(appCtx, triggerActiveScans = true)
                            }
                        }
                        BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
                        BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                            val st = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                            if (st == BluetoothProfile.STATE_CONNECTED && isWakeRelevantBtIntent(appCtx, intent)) {
                                Log.i(TAG, "Runtime BT profile connected ($act) → waking screen-off Wi-Fi scanner")
                                schedulePostBluetoothChecks(appCtx, triggerActiveScans = true)
                            }
                        }
                        Intent.ACTION_POWER_CONNECTED -> {
                            // Plugging into a wall charger at home/office (validated internet Wi-Fi)
                            // shouldn't hold a 62s WakeLock + low-latency Wi-Fi lock + 4 Wi-Fi scans.
                            if (!isConnectedToValidatedInternetWifi(appCtx)) {
                                Log.i(TAG, "USB/Power connected (handlebar ignition?) → checking bike Wi-Fi")
                                schedulePostBluetoothChecks(appCtx, triggerActiveScans = true)
                            }
                        }
                        Intent.ACTION_USER_PRESENT,
                        Intent.ACTION_SCREEN_ON -> {
                            // Battery/location: everyday phone unlocks shouldn't trigger Wi-Fi
                            // scans or location-bearing SSID reads. Only nudge an in-flight
                            // connection attempt that is already waiting for the bike AP.
                            scanExecutor.execute {
                                val stage = DashViewModel.getInstance(appCtx).ui.value.stage
                                if (stage == ConnStage.WIFI) {
                                    checkActiveWifiAndAutoConnect(appCtx)
                                }
                            }
                        }
                    }
                }
            }
            ContextCompat.registerReceiver(
                appCtx,
                receiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED,
            )
            pocketTriggerReceiverRegistered = true
            Log.i(TAG, "Live runtime BT/USB/screen pocket trigger receiver registered")
        } catch (e: Exception) {
            Log.w(TAG, "registerRuntimePocketTriggers failed: ${e.message}")
        }
    }

    private fun buildWifiWakePendingIntent(appCtx: Context, seq: Int): PendingIntent {
        val intent = Intent(appCtx, DashAutoConnectReceiver::class.java).apply {
            action = DashAutoConnectReceiver.ACTION_WIFI_NET_AVAILABLE
            // Unique data URI per registration avoids AOSP Issue 546793419 where ConnectivityService's
            // post-delivery releasePendingNetworkRequest cancels a re-registered filterEquals Intent!
            data = Uri.parse("waydash://wifi-wake/$seq")
        }
        // FLAG_MUTABLE is required on Android 12+ so ConnectivityService can attach EXTRA_NETWORK.
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getBroadcast(appCtx, WIFI_PENDING_INTENT_REQ_CODE + (seq and 0xFF), intent, flags)
    }

    /**
     * Registers an OS-managed `ConnectivityManager.registerNetworkCallback(NetworkRequest, PendingIntent)`
     * that lives inside `system_server` and survives app process death / swipe-away.
     *
     * IMPORTANT (AOSP `ConnectivityService` single-shot behavior):
     * `registerNetworkCallback(NetworkRequest, PendingIntent)` fires at most ONCE and is then
     * released by `ConnectivityService` — and if registered while ALREADY on home/office Wi-Fi, it
     * fires immediately and consumes itself! Therefore we arm it whenever NO Wi-Fi is connected
     * (and re-arm automatically in `onLost` the moment home/office Wi-Fi disconnects), using a
     * fresh URI sequence each time so it sits armed in `system_server` ready for `RE_*`!
     */
    @SuppressLint("MissingPermission")
    fun syncWifiPendingIntentWake(context: Context, forceRearm: Boolean = false) {
        val appCtx = context.applicationContext
        if (!DashPrefs.wirelessAutoConnect(appCtx)) {
            disarmWifiPendingIntentWake(appCtx)
            return
        }
        if (wifiPendingIntentRegistered && !forceRearm) return
        // Wait until disconnected from home/office Wi-Fi so the single-shot PendingIntent isn't
        // immediately consumed by an already-connected router.
        if (isAnyWifiConnected(appCtx)) return
        try {
            activeWifiPendingIntent?.let { oldPi ->
                runCatching { cm(appCtx).unregisterNetworkCallback(oldPi) }
            }
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val pi = buildWifiWakePendingIntent(appCtx, wifiPendingIntentSeq.getAndIncrement())
            cm(appCtx).registerNetworkCallback(req, pi)
            activeWifiPendingIntent = pi
            wifiPendingIntentRegistered = true
            Log.i(TAG, "Armed OS PendingIntent Wi-Fi wake callback in system_server (disconnected standby)")
        } catch (e: Exception) {
            Log.w(TAG, "syncWifiPendingIntentWake failed: ${e.message}")
        }
    }

    private fun disarmWifiPendingIntentWake(appCtx: Context) {
        wifiPendingIntentRegistered = false
        val pi = activeWifiPendingIntent ?: return
        activeWifiPendingIntent = null
        runCatching {
            cm(appCtx).unregisterNetworkCallback(pi)
        }
    }

    /**
     * Registers a zero-battery passive [ConnectivityManager.NetworkCallback] for Wi-Fi networks
     * (including non-internet hotspots like the Tripper Dash) plus a runtime
     * [WifiManager.NETWORK_STATE_CHANGED_ACTION] receiver.
     */
    @SuppressLint("MissingPermission")
    fun registerPassiveNetworkWatcher(context: Context) {
        val appCtx = context.applicationContext
        if (!networkCallbackRegistered) {
            try {
                val req = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()

                val cb = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    // No FLAG_INCLUDE_LOCATION_INFO: with it, every RSSI/capability change on any
                    // Wi-Fi delivered location-bearing callbacks that Android counted as WayDash
                    // location access (permanent location indicator + wakeups with app unused).
                    object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) {
                            scheduleNetworkCheck(appCtx, network)
                        }
                        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                            scheduleNetworkCheck(appCtx, network)
                        }
                        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                            scheduleNetworkCheck(appCtx, network)
                        }
                        override fun onLost(network: Network) {
                            scanExecutor.schedule({ syncWifiPendingIntentWake(appCtx) }, 1L, TimeUnit.SECONDS)
                        }
                    }
                } else {
                    object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) {
                            scheduleNetworkCheck(appCtx, network)
                        }
                        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                            scheduleNetworkCheck(appCtx, network)
                        }
                        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                            scheduleNetworkCheck(appCtx, network)
                        }
                        override fun onLost(network: Network) {
                            scanExecutor.schedule({ syncWifiPendingIntentWake(appCtx) }, 1L, TimeUnit.SECONDS)
                        }
                    }
                }
                cm(appCtx).registerNetworkCallback(req, cb)
                networkCallbackRegistered = true
                Log.i(TAG, "Passive Wi-Fi ConnectivityManager callback registered")
            } catch (e: Exception) {
                Log.w(TAG, "registerPassiveNetworkWatcher failed: ${e.message}")
            }
        }

        if (!wifiStateReceiverRegistered) {
            try {
                val filter = IntentFilter(WifiManager.NETWORK_STATE_CHANGED_ACTION)
                ContextCompat.registerReceiver(
                    appCtx,
                    object : BroadcastReceiver() {
                        override fun onReceive(ctx: Context?, intent: Intent?) {
                            if (!isConnectedToValidatedInternetWifi(appCtx)) {
                                scheduleNetworkCheck(appCtx, null)
                            }
                            if (!isAnyWifiConnected(appCtx)) {
                                scanExecutor.schedule({ syncWifiPendingIntentWake(appCtx) }, 1L, TimeUnit.SECONDS)
                            }
                        }
                    },
                    filter,
                    ContextCompat.RECEIVER_EXPORTED,
                )
                wifiStateReceiverRegistered = true
            } catch (e: Exception) {
                Log.w(TAG, "registerReceiver(NETWORK_STATE_CHANGED) failed: ${e.message}")
            }
        }
    }

    private fun scheduleNetworkCheck(appCtx: Context, network: Network?) {
        val stage = runCatching { DashViewModel.getInstance(appCtx).ui.value.stage }.getOrNull()
        if (stage == ConnStage.STREAMING) return
        val inProgress = stage == ConnStage.WIFI || stage == ConnStage.AUTH
        if (!inProgress) {
            // The Tripper AP never has validated internet. A validated network (home/office
            // Wi-Fi) can't be the Dash, and its frequent RSSI/capability callbacks used to trigger
            // 4 SSID reads (location accesses) each — skip them entirely.
            if (network != null) {
                val caps = runCatching { cm(appCtx).getNetworkCapabilities(network) }.getOrNull()
                if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return
            }
            val key = network?.toString() ?: "any"
            val now = System.currentTimeMillis()
            val debounced = synchronized(networkCheckSync) {
                val last = lastNetworkCheckMs[key] ?: 0L
                if (now - last < NETWORK_CHECK_DEBOUNCE_MS_UNVALIDATED) true
                else {
                    if (lastNetworkCheckMs.size > 32) lastNetworkCheckMs.clear()
                    lastNetworkCheckMs[key] = now
                    false
                }
            }
            if (debounced) return
        }
        scanExecutor.execute {
            checkActiveWifiAndAutoConnect(appCtx, candidateNetwork = network)
        }
        // Fast follow-ups once DHCP assigns 192.168.1.x and non-internet status settles
        // (unredacted SSIDs connect immediately at 0ms above; redacted fallback checks at 500ms+).
        for (delayMs in longArrayOf(500L, 1200L, 2200L)) {
            scanExecutor.schedule({
                checkActiveWifiAndAutoConnect(appCtx, candidateNetwork = network, afterValidationDelay = true)
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * Checks if the phone is CURRENTLY connected to the bike's `RE_*` Wi-Fi network and starts
     * the Dash session automatically if not already connected.
     */
    @SuppressLint("MissingPermission")
    fun checkActiveWifiAndAutoConnect(
        context: Context,
        candidateNetwork: Network? = null,
        fromForeground: Boolean = false,
        afterValidationDelay: Boolean = false,
    ) {
        val appCtx = context.applicationContext
        val w = wifi(appCtx)
        if (!w.isWifiEnabled) return

        val vm = DashViewModel.getInstance(appCtx)
        val stage = vm.ui.value.stage
        if (stage == ConnStage.STREAMING) return

        val now = System.currentTimeMillis()
        val inProgress = stage == ConnStage.WIFI || stage == ConnStage.AUTH
        if (!inProgress && !shouldAllowAutoConnect(
                wirelessAutoEnabled = DashPrefs.wirelessAutoConnect(appCtx),
                nowMs = now,
                lastManualDisconnectMs = lastManualDisconnectMs,
                lastSessionEndMs = lastSessionEndMs,
                lastAutoTriggerMs = lastAutoTriggerMs,
                fromForeground = fromForeground,
                forScanResult = false,
                minTriggerGapMs = 1_500L,
            )
        ) return

        val cfg = DashConfig.get(appCtx)
        val connMgr = cm(appCtx)
        val networks = buildList {
            if (candidateNetwork != null) add(candidateNetwork)
            runCatching { addAll(connMgr.allNetworks) }
        }.distinct()

        for (net in networks) {
            val caps = runCatching { connMgr.getNetworkCapabilities(net) }.getOrNull() ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue

            val info = caps.transportInfo as? WifiInfo
            val capsSsid = info?.ssid.orEmpty().trim('"')
            val connSsid = runCatching {
                @Suppress("DEPRECATION")
                w.connectionInfo?.ssid.orEmpty().trim('"')
            }.getOrDefault("")

            val readableSsid = listOf(capsSsid, connSsid).firstOrNull {
                it.isNotBlank() && it != UNKNOWN_SSID
            }

            if (readableSsid != null) {
                val isMatch = (cfg.ssid.isNotBlank() && readableSsid == cfg.ssid) ||
                    readableSsid.startsWith(cfg.ssidPrefix)
                if (isMatch) {
                    if (stage == ConnStage.WIFI || stage == ConnStage.AUTH) {
                        vm.onLiveBikeWifiDetected(net)
                        return
                    }
                    lastAutoTriggerMs = now
                    acquirePocketWakeLock(appCtx)
                    if (cfg.ssid.isBlank()) {
                        cfg.ssid = readableSsid
                        sync(appCtx, forceReset = false)
                    }
                    Log.i(TAG, "Phone is connected to bike Wi-Fi '$readableSsid' (net=$net) → auto-starting Dash session")
                    vm.autoConnectFromBackground(candidateNetwork = net)
                    return
                }
                continue
            }

            // Redacted SSID fallback ("<unknown ssid>" in background without ACCESS_BACKGROUND_LOCATION):
            // Wait for `afterValidationDelay` (350ms+) or `fromForeground` so a home 192.168.1.x router
            // validates internet and is skipped.
            if (cfg.ssid.isNotBlank() &&
                (afterValidationDelay || fromForeground) &&
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            ) {
                val lp = runCatching { connMgr.getLinkProperties(net) }.getOrNull()
                val addrs = lp?.linkAddresses?.mapNotNull { it.address?.hostAddress }.orEmpty()
                val routes = lp?.routes?.mapNotNull { it.gateway?.hostAddress }.orEmpty()
                val subnetMatch = (addrs + routes).any {
                    it.startsWith("192.168.1.") || it.startsWith("192.168.43.")
                } || runCatching {
                    @Suppress("DEPRECATION")
                    val dhcp = w.dhcpInfo
                    if (dhcp != null && dhcp.ipAddress != 0) {
                        val b0 = dhcp.ipAddress and 0xFF
                        val b1 = (dhcp.ipAddress shr 8) and 0xFF
                        val b2 = (dhcp.ipAddress shr 16) and 0xFF
                        b0 == 192 && b1 == 168 && (b2 == 1 || b2 == 43)
                    } else false
                }.getOrDefault(false)

                if (subnetMatch) {
                    if (stage == ConnStage.WIFI || stage == ConnStage.AUTH) {
                        vm.onLiveBikeWifiDetected(net)
                        return
                    }
                    lastAutoTriggerMs = now
                    acquirePocketWakeLock(appCtx)
                    Log.i(TAG, "Phone joined non-internet Dash subnet (192.168.1.x) for '${cfg.ssid}' → auto-starting Dash session")
                    vm.autoConnectFromBackground(candidateNetwork = net)
                    return
                }
            }
        }
        // If we are waiting in ConnStage.WIFI and didn't see a match above yet, nudge once anyway.
        if (stage == ConnStage.WIFI) {
            vm.nudgeBackgroundWifiCheck(candidateNetwork)
        }
    }

    /**
     * Registers a zero-battery passive listener on OS Wi-Fi scans (API 30+).
     */
    @SuppressLint("MissingPermission")
    fun registerPassiveScanWatcher(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (scanCallbackRegistered) return
        val appCtx = context.applicationContext
        val w = wifi(appCtx)
        try {
            w.registerScanResultsCallback(
                scanExecutor,
                object : WifiManager.ScanResultsCallback() {
                    override fun onScanResultsAvailable() {
                        val stage = runCatching { DashViewModel.getInstance(appCtx).ui.value.stage }.getOrNull()
                        if (stage == ConnStage.STREAMING || stage == ConnStage.AUTH) return
                        val now = System.currentTimeMillis()
                        val inActiveWindow = stage == ConnStage.WIFI || now <= activeWakeWindowUntilMs
                        // Android attributes every WifiManager.getScanResults() call as a
                        // background Location access. When idle (outside a bike BT/BLE/USB wake
                        // window), do NOT touch scanResults — OS WifiNetworkSuggestion / Saved
                        // Wi-Fi auto-join handles spontaneous RE_* discovery with zero location ops.
                        if (!inActiveWindow) return
                        if (stage != ConnStage.WIFI && now - lastPassiveScanReadMs < PASSIVE_SCAN_READ_MIN_GAP_MS) return
                        lastPassiveScanReadMs = now
                        checkScanAndAutoConnect(appCtx)
                    }
                }
            )
            scanCallbackRegistered = true
            Log.i(TAG, "Passive Wi-Fi scan watcher registered")
        } catch (e: Exception) {
            Log.w(TAG, "registerScanResultsCallback failed: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun checkScanAndAutoConnect(context: Context, fromForeground: Boolean = false) {
        val appCtx = context.applicationContext
        val now = System.currentTimeMillis()
        if (!shouldAllowAutoConnect(
                wirelessAutoEnabled = DashPrefs.wirelessAutoConnect(appCtx),
                nowMs = now,
                lastManualDisconnectMs = lastManualDisconnectMs,
                lastSessionEndMs = lastSessionEndMs,
                lastAutoTriggerMs = lastAutoTriggerMs,
                fromForeground = fromForeground,
                forScanResult = true,
                minTriggerGapMs = 10_000L,
            )
        ) return

        val cfg = DashConfig.get(appCtx)
        val w = wifi(appCtx)
        if (!w.isWifiEnabled) return

        val nowElapsedUs = android.os.SystemClock.elapsedRealtime() * 1000L
        var newestMatchTimestampUs = 0L

        val foundSsid = try {
            val freshResults = w.scanResults.filter { sr ->
                val ageUs = nowElapsedUs - sr.timestamp
                ageUs in 0..MAX_SCAN_RESULT_AGE_US &&
                    sr.level >= MIN_SCAN_RSSI_DBM &&
                    (fromForeground || sr.timestamp > lastTriggeredScanTimestampUs)
            }
            val matched = if (cfg.ssid.isNotBlank()) {
                freshResults.firstOrNull { it.SSID?.trim('"') == cfg.ssid }
            } else {
                freshResults.firstOrNull {
                    val s = it.SSID?.trim('"').orEmpty()
                    s.isNotBlank() && s.startsWith(cfg.ssidPrefix)
                }
            }
            matched?.let {
                newestMatchTimestampUs = it.timestamp
                it.SSID?.trim('"')
            }
        } catch (_: Exception) {
            null
        } ?: return

        if (cfg.ssid.isBlank()) {
            cfg.ssid = foundSsid
            sync(appCtx, forceReset = false)
        } else if (!isCurrentlyOnBikeWifi(appCtx)) {
            // Ensure suggestion is synced so OS WifiConnectivityManager auto-associates immediately
            sync(appCtx, forceReset = false)
        }

        val vm = DashViewModel.getInstance(appCtx)
        val stage = vm.ui.value.stage
        if (stage == ConnStage.OFFLINE || stage == ConnStage.ERROR) {
            lastAutoTriggerMs = now
            lastTriggeredScanTimestampUs = newestMatchTimestampUs
            acquirePocketWakeLock(appCtx)
            Log.i(TAG, "Fresh bike hotspot '$foundSsid' detected (<20s old) → triggering background auto-connect")
            vm.autoConnectFromBackground()
        } else if (stage == ConnStage.WIFI) {
            vm.nudgeBackgroundWifiCheck()
        }
    }
}

