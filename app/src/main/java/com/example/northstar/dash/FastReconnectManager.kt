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
    /**
     * 4-state connectivity model preventing PendingIntent wakeup loops:
     *  • [INDOOR_QUIET]: Healthy trusted internet Wi-Fi (home/office) → zero broad demand, zero BLE/motion.
     *  • [WIFI_OCCUPIED]: Any unrelated/unresolved Wi-Fi (including Home Wi-Fi before VALIDATED,
     *    captive portals, or unrelated offline APs) → broad requestNetwork(PI) MUST stay disabled!
     *  • [OUTDOOR_ARMED]: Wi-Fi enabled & confirmed disconnected → broad untrusted requestNetwork(PI) armed.
     *  • [DASH_SESSION]: Candidate handoff or authenticated ride → session-owned hold lease.
     */
    enum class ConnectivityState {
        INDOOR_QUIET,
        WIFI_OCCUPIED,
        OUTDOOR_ARMED,
        DASH_SESSION,
    }

    // Cooldown after user explicitly taps Disconnect so the app doesn't immediately re-link
    internal const val MANUAL_DISCONNECT_COOLDOWN_MS = 120_000L
    // Cooldown after a real streaming ride ends so residual cached scans don't re-wake after key-off
    internal const val SESSION_END_COOLDOWN_MS = 45_000L
    // Per-departure failure budget: prevents failed-auth -> lease-release -> onLost -> reconnect loops
    internal const val MAX_BG_FAILURES_PER_DEPARTURE = 2
    internal const val BG_FAILURE_COOLDOWN_MS = 10 * 60_000L
    // Suppress onLost re-arm briefly after our own lease release
    private const val SELF_LEASE_RELEASE_SUPPRESS_MS = 8_000L
    // Maximum age of a Wi-Fi ScanResult to be considered "live" (20 seconds in microseconds)
    private const val MAX_SCAN_RESULT_AGE_US = 20_000_000L
    // Minimum RSSI (dBm) to trigger auto-connect so weak ghost beacons don't wake the app
    private const val MIN_SCAN_RSSI_DBM = -82
    // Seat-level BLE RSSI threshold for experimental JioTag 2 / Find Hub proximity hint
    internal const val BLE_PROXIMITY_RSSI_DBM = -75
    // Pocket WakeLock & Wi-Fi demand lease covering Tripper cold boot
    private const val POCKET_WAKELOCK_MS = 62_000L
    private const val POCKET_WIFI_DEMAND_MS = 65_000L
    // Android allows 4 foreground startScan() calls per 2-minute window; background is 1 per 30 min
    private const val BG_SCAN_WINDOW_MS = 125_000L
    private const val BG_SCAN_MAX_PER_WINDOW = 4
    private const val BG_SCAN_MIN_INTERVAL_MS = 5_500L
    private const val BLE_WAKE_COOLDOWN_MS = 5 * 60_000L
    // Outdoor-only motion wake cooldown
    private const val MOTION_WAKE_COOLDOWN_MS = 75_000L
    // Opportunistic USER_PRESENT background scan nudge respects Android's 1-per-30-min bg limit
    private const val SCREEN_ON_SCAN_COOLDOWN_MS = 30 * 60_000L
    private const val POST_BT_FULL_SCHEDULE_COOLDOWN_MS = 120_000L
    private const val NETWORK_CHECK_DEBOUNCE_MS_UNVALIDATED = 3_000L
    private const val PASSIVE_SCAN_READ_MIN_GAP_MS = 5_000L
    private const val PASSIVE_SCAN_IDLE_GAP_MS = 20_000L
    private const val ACTIVE_WAKE_WINDOW_MS = 75_000L
    private const val MAX_BLE_FILTERS = 8
    private const val BLE_PENDING_INTENT_REQ_CODE = 4709
    private const val WIFI_PENDING_INTENT_REQ_CODE = 4710

    // Google Find Hub / Eddystone service UUID (AD type 0x16 service data, frame 0x40 normal / 0x41 separated)
    private val UUID_GOOGLE_FMDN: android.os.ParcelUuid by lazy {
        android.os.ParcelUuid.fromString("0000feaa-0000-1000-8000-00805f9b34fb")
    }

    private val BIKE_BT_NAME_TOKENS = listOf(
        "re_", "re-", "royal", "enfield", "tripper", "guerrilla", "himalayan",
        "him450", "grr450", "k1g",
        "bluarmor", "sena", "cardo", "packtalk", "parani", "fodsports", "ejeas",
        "axor", "vimoto", "freedconn", "asmax", "lexin", "interphone", "midland",
        "n-com", "schuberth", "intercom", "helmet",
    )

    @Volatile private var scanCallbackRegistered = false
    @Volatile private var networkCallbackRegistered = false
    @Volatile private var defaultNetworkCallbackRegistered = false
    @Volatile private var wifiPendingIntentRegistered = false
    @Volatile private var activeWifiPendingIntent: PendingIntent? = null
    @Volatile private var wifiStateReceiverRegistered = false
    @Volatile private var pocketTriggerReceiverRegistered = false
    @Volatile private var motionTriggerArmed = false
    @Volatile private var lastManualDisconnectMs = 0L
    @Volatile private var lastSessionEndMs = 0L
    @Volatile private var selfReleasedLeaseUntilMs = 0L
    @Volatile private var lastAutoTriggerMs = 0L
    @Volatile private var lastBleWakeMs = 0L
    @Volatile private var lastMotionWakeMs = 0L
    @Volatile private var lastScreenOnScanMs = 0L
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

    private val outdoorDemandSync = Any()
    private var standingOutdoorWifiDemandCb: ConnectivityManager.NetworkCallback? = null

    private val bgScanSync = Any()
    private val recentBgScanTimestampsMs = ArrayDeque<Long>()

    private val scanExecutor by lazy {
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "waydash-passive-scan").apply { isDaemon = true }
        }
    }

    /**
     * Canonical untrusted-compatible outdoor Wi-Fi demand request (AOSP Android 17).
     * Removes `NET_CAPABILITY_INTERNET` and `NET_CAPABILITY_TRUSTED` so `UntrustedWifiNetworkFactory`
     * enables auto-join of our untrusted `RE_*` suggestion while keeping default `NOT_RESTRICTED`
     * and `NOT_VPN` capabilities intact.
     */
    fun buildOutdoorWifiDemandRequest(): NetworkRequest =
        NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)
            .build()

    /**
     * Pure 4-state connectivity classifier so untrusted `VALIDATED` networks never falsely enter
     * [ConnectivityState.INDOOR_QUIET] and unresolved/non-validated Wi-Fi enters [ConnectivityState.WIFI_OCCUPIED]
     * (never re-arming broad `requestNetwork(PI)` while any Wi-Fi is already associated!).
     */
    internal fun classifyConnectivityState(
        inActiveDashSession: Boolean,
        anyWifiConnected: Boolean,
        hasTrustedValidatedInternetWifi: Boolean,
        onBikeWifi: Boolean,
    ): ConnectivityState = when {
        inActiveDashSession || onBikeWifi -> ConnectivityState.DASH_SESSION
        hasTrustedValidatedInternetWifi -> ConnectivityState.INDOOR_QUIET
        anyWifiConnected -> ConnectivityState.WIFI_OCCUPIED
        else -> ConnectivityState.OUTDOOR_ARMED
    }

    /**
     * Pure check matching Google Find Hub `0xFEAA` service-data frames (`0x40` normal, `0x41` separated)
     * using mask `0xFE` — rejecting Eddystone UID (`0x00`), URL (`0x10`), TLM (`0x20`), EID (`0x30`).
     */
    internal fun isFindHubServiceDataFrame(firstByte: Byte): Boolean =
        (firstByte.toInt() and 0xFE) == 0x40

    /**
     * Staggered post-ignition check schedule covering Tripper Dash's 18–50s Linux AP cold boot.
     */
    internal fun buildPostIgnitionCheckDelaysSec(): LongArray =
        longArrayOf(0L, 4L, 9L, 16L, 23L, 31L, 40L, 50L, 60L)

    /**
     * Strategic active Wi-Fi scan wakeups (<= 4 scans in 2 min) for foreground / Ride recovery.
     */
    internal fun buildWifiScanTriggerDelaysSec(): LongArray =
        longArrayOf(4L, 16L, 30L, 48L)

    /** 3-scan wakeup schedule when outdoor `TYPE_SIGNIFICANT_MOTION` wakes out of Deep Doze. */
    internal fun buildMotionScanTriggerDelaysSec(): LongArray =
        longArrayOf(4L, 20L, 40L)

    internal fun isDashSubnetAddress(addr: String?): Boolean {
        val a = addr ?: return false
        return a.startsWith("192.168.1.") || a.startsWith("192.168.43.")
    }

    internal fun hasDashSubnetLinkProperties(lp: LinkProperties?): Boolean {
        if (lp == null) return false
        val addrs = lp.linkAddresses.mapNotNull { it.address?.hostAddress }
        val routes = lp.routes.mapNotNull { it.gateway?.hostAddress }
        return (addrs + routes).any { isDashSubnetAddress(it) }
    }

    /**
     * Pure gate deciding whether `WifiManager.ScanResultsCallback.onScanResultsAvailable()` may
     * read `scanResults` (which Android logs as a location op).
     *  • At home/office (validated internet Wi-Fi): NEVER read unless already in `ConnStage.WIFI`.
     *  • Off home Wi-Fi (outdoors / parking / 5G): allowed (throttled to 20s idle / 5s active wake)
     *    when a paired Dash SSID is known, so Wi-Fi-only riders auto-connect with zero BT setup.
     */
    internal fun shouldReadPassiveScanResults(
        wirelessAutoEnabled: Boolean,
        stage: ConnStage?,
        onValidatedInternetWifi: Boolean,
        hasPairedSsid: Boolean,
        nowMs: Long,
        activeWakeWindowUntilMs: Long,
        lastReadMs: Long,
    ): Boolean {
        if (!wirelessAutoEnabled) return false
        if (stage == ConnStage.STREAMING || stage == ConnStage.AUTH) return false
        if (stage == ConnStage.WIFI) return true
        if (onValidatedInternetWifi) return false
        val inActiveWindow = nowMs <= activeWakeWindowUntilMs
        if (!inActiveWindow && !hasPairedSsid) return false
        val minGap = if (inActiveWindow) PASSIVE_SCAN_READ_MIN_GAP_MS else PASSIVE_SCAN_IDLE_GAP_MS
        return lastReadMs == 0L || nowMs - lastReadMs >= minGap
    }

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
        val appCtx = context.applicationContext
        val dev = androidx.core.content.IntentCompat.getParcelableExtra(
            intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java,
        ) ?: return true
        val canReadName = DeviceReadiness.hasBluetoothConnectPermission(appCtx)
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
        if (isAnyWifiConnected(appCtx)) return
        synchronized(wifiDemandSync) {
            demandAppCtx = appCtx
            if (pocketWifiDemandCb == null) {
                val req = buildOutdoorWifiDemandRequest()
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(net: Network) {
                        scheduleNetworkCheck(appCtx, net)
                    }
                    override fun onCapabilitiesChanged(net: Network, caps: NetworkCapabilities) {
                        if (isTrustedValidatedInternetCapabilities(caps)) {
                            releasePocketWifiDemand()
                        } else {
                            scheduleNetworkCheck(appCtx, net)
                        }
                    }
                    override fun onLinkPropertiesChanged(net: Network, lp: LinkProperties) {
                        scheduleNetworkCheck(appCtx, net, bypassDebounce = hasDashSubnetLinkProperties(lp))
                    }
                }
                runCatching {
                    cm(appCtx).requestNetwork(req, cb)
                    pocketWifiDemandCb = cb
                    Log.i(TAG, "Pre-registered untrusted Wi-Fi demand for ${durationMs / 1000}s pocket wake window")
                }.onFailure { e ->
                    Log.w(TAG, "acquirePocketWifiDemand failed: ${e.message}")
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

    /**
     * Evaluates the current 4-state connectivity model (`INDOOR_QUIET`, `WIFI_OCCUPIED`,
     * `OUTDOOR_ARMED`, `DASH_SESSION`) so broad outdoor demand is ONLY armed when Wi-Fi is
     * confirmed disconnected (never on Home Wi-Fi or unresolved Wi-Fi).
     */
    fun currentConnectivityState(context: Context): ConnectivityState {
        val appCtx = context.applicationContext
        val stage = DashViewModel.getInstance(appCtx).ui.value.stage
        val inDash = stage == ConnStage.STREAMING || stage == ConnStage.AUTH || stage == ConnStage.WIFI
        return classifyConnectivityState(
            inActiveDashSession = inDash,
            anyWifiConnected = isAnyWifiConnected(appCtx),
            hasTrustedValidatedInternetWifi = isConnectedToValidatedInternetWifi(appCtx),
            onBikeWifi = isCurrentlyOnBikeWifi(appCtx),
        )
    }

    /**
     * Standing zero-WakeLock outdoor untrusted Wi-Fi demand.
     * Held ONLY in [ConnectivityState.OUTDOOR_ARMED] when wireless auto-connect is enabled,
     * a paired Dash SSID exists, and neither cooldown nor failure budget is active.
     */
    @SuppressLint("MissingPermission")
    fun syncOutdoorWifiDemand(context: Context) {
        val appCtx = context.applicationContext
        synchronized(wifiDemandSync) { if (demandAppCtx == null) demandAppCtx = appCtx }
        val enabled = DashPrefs.wirelessAutoConnect(appCtx)
        val hasSsid = DashConfig.get(appCtx).ssid.isNotBlank()
        val state = currentConnectivityState(appCtx)
        val now = System.currentTimeMillis()
        if (!enabled || !hasSsid || state != ConnectivityState.OUTDOOR_ARMED ||
            isBgFailureBudgetExhausted(appCtx, now) ||
            now < selfReleasedLeaseUntilMs
        ) {
            releaseOutdoorWifiDemand()
            if (state == ConnectivityState.INDOOR_QUIET) {
                DashPrefs.clearBgFailures(appCtx)
                disarmBleIgnitionWake(appCtx)
                disarmMotionPocketWake(appCtx)
                if (enabled) WifiArmJobService.scheduleWhenOnWifi(appCtx)
            }
            return
        }
        synchronized(outdoorDemandSync) {
            if (standingOutdoorWifiDemandCb != null) return
            val req = buildOutdoorWifiDemandRequest()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(net: Network) {
                    scheduleNetworkCheck(appCtx, net)
                }
                override fun onCapabilitiesChanged(net: Network, caps: NetworkCapabilities) {
                    if (isTrustedValidatedInternetCapabilities(caps)) {
                        scanExecutor.execute {
                            DashPrefs.clearBgFailures(appCtx)
                            releaseOutdoorWifiDemand()
                            disarmWifiPendingIntentWake(appCtx)
                            disarmBleIgnitionWake(appCtx)
                            disarmMotionPocketWake(appCtx)
                            WifiArmJobService.scheduleWhenOnWifi(appCtx)
                        }
                    } else {
                        scheduleNetworkCheck(appCtx, net)
                    }
                }
                override fun onLinkPropertiesChanged(net: Network, lp: LinkProperties) {
                    scheduleNetworkCheck(appCtx, net, bypassDebounce = hasDashSubnetLinkProperties(lp))
                }
                override fun onLost(net: Network) {
                    scanExecutor.schedule({
                        reconcileAfterWifiLoss(appCtx)
                    }, 1500L, TimeUnit.MILLISECONDS)
                }
            }
            runCatching {
                cm(appCtx).requestNetwork(req, cb)
                standingOutdoorWifiDemandCb = cb
                Log.i(TAG, "Armed zero-WakeLock outdoor untrusted Wi-Fi demand")
            }.onFailure { e ->
                Log.w(TAG, "syncOutdoorWifiDemand failed: ${e.message}")
            }
        }
    }

    fun releaseOutdoorWifiDemand() {
        val ctx = synchronized(wifiDemandSync) { demandAppCtx }
        synchronized(outdoorDemandSync) {
            val cb = standingOutdoorWifiDemandCb ?: return
            standingOutdoorWifiDemandCb = null
            if (ctx != null) {
                runCatching { cm(ctx).unregisterNetworkCallback(cb) }
            }
        }
    }

    private fun reconcileAfterWifiLoss(appCtx: Context) {
        val now = System.currentTimeMillis()
        if (now < selfReleasedLeaseUntilMs) {
            Log.d(TAG, "Skipping immediate re-arm after self-released lease")
            return
        }
        if (isBgFailureBudgetExhausted(appCtx, now)) {
            Log.i(TAG, "Background failure budget active — skipping auto re-arm until explicit Ride or home Wi-Fi")
            return
        }
        syncWifiPendingIntentWake(appCtx)
        syncOutdoorWifiDemand(appCtx)
        syncMotionPocketWake(appCtx)
        syncBleIgnitionWake(appCtx)
    }

    /** Called by [WifiArmJobService] when the phone steps off home/office Wi-Fi onto cellular. */
    fun onLeftWifiToCellular(context: Context) {
        val appCtx = context.applicationContext
        ensureWatchersRegistered(appCtx)
        reconcileAfterWifiLoss(appCtx)
    }

    fun notifySelfLeaseReleased() {
        selfReleasedLeaseUntilMs = System.currentTimeMillis() + SELF_LEASE_RELEASE_SUPPRESS_MS
    }

    fun isBgFailureBudgetExhausted(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val cooldownUntil = DashPrefs.bgCooldownUntilMs(context)
        if (cooldownUntil > 0L && nowMs < cooldownUntil) return true
        val manualMs = maxOf(lastManualDisconnectMs, DashPrefs.manualDisconnectMs(context))
        if (manualMs > 0L && nowMs - manualMs < MANUAL_DISCONNECT_COOLDOWN_MS) return true
        return false
    }

    /**
     * Records a background auth/connect failure so failed auth -> lease release -> onLost cannot
     * spin in an infinite untrusted-AP reconnect loop (persisted across process death).
     */
    fun recordBgConnectionFailure(context: Context) {
        val appCtx = context.applicationContext
        val now = System.currentTimeMillis()
        notifySelfLeaseReleased()
        val nextCount = DashPrefs.bgFailureCount(appCtx) + 1
        val cooldownUntil = if (nextCount >= MAX_BG_FAILURES_PER_DEPARTURE) {
            now + BG_FAILURE_COOLDOWN_MS
        } else {
            now + 90_000L
        }
        DashPrefs.recordBgFailure(appCtx, nextCount, cooldownUntil)
        disarmWifiPendingIntentWake(appCtx)
        releaseOutdoorWifiDemand()
        Log.i(TAG, "Recorded bg connect failure #$nextCount → auto-arm suppressed for ${(cooldownUntil - now) / 1000}s")
    }

    /** Explicit user Ride action (Ride Tile / Connect button) clears all failure budgets & latches. */
    fun clearFailureBudgetForExplicitRide(context: Context) {
        val appCtx = context.applicationContext
        lastManualDisconnectMs = 0L
        lastSessionEndMs = 0L
        selfReleasedLeaseUntilMs = 0L
        DashPrefs.clearBgFailures(appCtx)
        DashPrefs.setManualDisconnectMs(appCtx, 0L)
    }

    fun notifyManualDisconnect(context: Context? = null) {
        val now = System.currentTimeMillis()
        lastManualDisconnectMs = now
        notifySelfLeaseReleased()
        (context ?: synchronized(wifiDemandSync) { demandAppCtx })?.let { ctx ->
            DashPrefs.setManualDisconnectMs(ctx, now)
            disarmWifiPendingIntentWake(ctx)
        }
        releaseOutdoorWifiDemand()
        releasePocketWifiDemand()
        releasePocketWakeLock()
    }

    fun notifySessionStarted(context: Context? = null) {
        lastBleWakeMs = 0L
        (context ?: synchronized(wifiDemandSync) { demandAppCtx })?.let { ctx ->
            DashPrefs.clearBgFailures(ctx)
        }
        releasePocketWifiDemand()
        releasePocketWakeLock()
    }

    fun notifySessionEnded() {
        lastSessionEndMs = System.currentTimeMillis()
        lastBleWakeMs = 0L
        activeWakeWindowUntilMs = 0L
        notifySelfLeaseReleased()
        releasePocketWifiDemand()
        releasePocketWakeLock()
        val ctx = synchronized(wifiDemandSync) { demandAppCtx }
        if (ctx != null) {
            scanExecutor.schedule({
                syncWifiPendingIntentWake(ctx, forceRearm = true)
                syncOutdoorWifiDemand(ctx)
                syncMotionPocketWake(ctx)
                syncBleIgnitionWake(ctx, forceRearm = false)
            }, 9L, TimeUnit.SECONDS)
        }
    }

    fun clearManualDisconnectCooldown() {
        lastManualDisconnectMs = 0L
        lastSessionEndMs = 0L
        synchronized(wifiDemandSync) { demandAppCtx }?.let { ctx ->
            DashPrefs.setManualDisconnectMs(ctx, 0L)
            DashPrefs.clearBgFailures(ctx)
        }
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

    /**
     * Pure capability test for trusted validated internet Wi-Fi (Home / Office).
     * Requires BOTH `NET_CAPABILITY_TRUSTED` and `NET_CAPABILITY_INTERNET` in addition to
     * `NET_CAPABILITY_VALIDATED`, because Android 17 `NetworkMonitor` marks untrusted offline
     * networks as `VALIDATED` when internet validation is skipped!
     */
    internal fun isTrustedValidatedInternetCapabilities(caps: NetworkCapabilities?): Boolean {
        if (caps == null) return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /** True when the phone is on a normal trusted internet-validated Wi-Fi (home/office — never the Dash). */
    @SuppressLint("MissingPermission")
    internal fun isConnectedToValidatedInternetWifi(context: Context): Boolean = runCatching {
        val connMgr = cm(context)
        val cfg = DashConfig.get(context.applicationContext)
        connMgr.allNetworks.any { net ->
            val caps = connMgr.getNetworkCapabilities(net) ?: return@any false
            if (!isTrustedValidatedInternetCapabilities(caps)) return@any false
            val info = caps.transportInfo as? WifiInfo
            val ssid = info?.ssid.orEmpty().trim('"')
            val isDashSsid = ssid.isNotBlank() && ssid != UNKNOWN_SSID &&
                ((cfg.ssid.isNotBlank() && ssid == cfg.ssid) || ssid.startsWith(cfg.ssidPrefix))
            !isDashSsid
        }
    }.getOrDefault(false)

    /**
     * Build a 1-tap system intent ([Settings.ACTION_WIFI_ADD_NETWORKS], API 30+) — kept for legacy
     * callers only; WayDash v2.0.9 uses untrusted `WifiNetworkSuggestion` instead of Saved Wi-Fi.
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
                } else if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)) {
                    val lp = connMgr.getLinkProperties(net)
                    val addrs = lp?.linkAddresses?.mapNotNull { it.address?.hostAddress }.orEmpty()
                    val routes = lp?.routes?.mapNotNull { it.gateway?.hostAddress }.orEmpty()
                    (addrs + routes).any { it.startsWith("192.168.1.") || it.startsWith("192.168.43.") }
                } else false
            }
        }.getOrDefault(false)
    }

    /** Ensure passive OS listeners, PendingIntent Wi-Fi demand, outdoor demand, and optional triggers are registered. */
    fun ensureWatchersRegistered(context: Context) {
        val appCtx = context.applicationContext
        synchronized(wifiDemandSync) { if (demandAppCtx == null) demandAppCtx = appCtx }
        registerPassiveNetworkWatcher(appCtx)
        registerDefaultNetworkWatcher(appCtx)
        syncWifiPendingIntentWake(appCtx)
        syncOutdoorWifiDemand(appCtx)
        registerPassiveScanWatcher(appCtx)
        registerRuntimePocketTriggers(appCtx)
        syncBleIgnitionWake(appCtx)
        syncMotionPocketWake(appCtx)
    }

    /**
     * Entry point for the OS-managed `ConnectivityManager.requestNetwork(outdoorReq, PendingIntent)`
     * broadcast delivered to the non-exported [DashInternalWakeReceiver].
     *
     * Android's `ConnectivityService` schedules release of the PendingIntent request as soon as
     * this broadcast completes (`releasePendingNetworkRequest`). Therefore:
     *  • Reject stale generations (`seq != persistedActiveSeq`).
     *  • If the delivered network is trusted internet Wi-Fi (Home/Office) or unresolved occupied
     *    Wi-Fi, consume quietly WITHOUT re-registering broad demand (prevents infinite wake loop!).
     *  • If it is an untrusted/Dash candidate, hand off immediately to [DashViewModel] (which
     *    acquires the in-process hold lease and verifies `heldNetwork == deliveredNetwork`).
     */
    @SuppressLint("MissingPermission")
    fun onWifiNetworkPendingIntent(context: Context, network: Network?, seq: Int = 0) {
        val appCtx = context.applicationContext
        val expectedSeq = DashPrefs.activeWifiPendingIntentSeq(appCtx)
        if (seq > 0 && expectedSeq > 0 && seq != expectedSeq) {
            Log.d(TAG, "Ignoring stale Wi-Fi PendingIntent delivery (seq=$seq != active=$expectedSeq)")
            return
        }
        wifiPendingIntentRegistered = false
        activeWifiPendingIntent = null
        DashPrefs.setActiveWifiPendingIntentSeq(appCtx, 0)
        if (!DashPrefs.wirelessAutoConnect(appCtx)) return
        if (isBgFailureBudgetExhausted(appCtx)) {
            Log.i(TAG, "Wi-Fi PendingIntent delivered during failure cooldown — ignoring")
            return
        }

        val caps = network?.let { runCatching { cm(appCtx).getNetworkCapabilities(it) }.getOrNull() }
        val isTrustedWifi = caps != null &&
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            !isCurrentlyOnBikeWifi(appCtx)
        if (isTrustedWifi) {
            Log.d(TAG, "Wi-Fi PendingIntent matched trusted Wi-Fi — entering INDOOR/OCCUPIED quietly")
            releaseOutdoorWifiDemand()
            disarmBleIgnitionWake(appCtx)
            disarmMotionPocketWake(appCtx)
            if (isTrustedValidatedInternetCapabilities(caps)) {
                DashPrefs.clearBgFailures(appCtx)
            }
            WifiArmJobService.scheduleWhenOnWifi(appCtx)
            registerPassiveNetworkWatcher(appCtx)
            registerDefaultNetworkWatcher(appCtx)
            return
        }

        ensureWatchersRegistered(appCtx)
        acquirePocketWakeLock(appCtx, 15_000L)
        scheduleNetworkCheck(appCtx, network, bypassDebounce = true)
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

    /**
     * Experimental JioTag 2 / Find Hub (`0xFEAA`) BLE proximity hint (opt-in only).
     * Never authorizes projection or launches GPS on its own — only verifies outdoor Wi-Fi demand
     * is freshly armed when a close (`>= -75 dBm`) beacon is seen while outdoors.
     */
    fun onBleProximityHint(context: Context, maxRssi: Int, resultCount: Int) {
        val appCtx = context.applicationContext
        if (DashPrefs.autoConnectMode(appCtx) != DashPrefs.AutoConnectMode.EXPERIMENTAL_BLE) return
        if (maxRssi < BLE_PROXIMITY_RSSI_DBM) {
            Log.d(TAG, "Ignoring distant Find Hub BLE hit (rssi=$maxRssi < $BLE_PROXIMITY_RSSI_DBM, count=$resultCount)")
            return
        }
        val state = currentConnectivityState(appCtx)
        if (state != ConnectivityState.OUTDOOR_ARMED) return
        val now = System.currentTimeMillis()
        if (now - lastBleWakeMs < BLE_WAKE_COOLDOWN_MS) return
        if (isBgFailureBudgetExhausted(appCtx, now)) return
        lastBleWakeMs = now
        Log.i(TAG, "Close Find Hub / JioTag 2 BLE hint (rssi=$maxRssi dBm) → ensuring outdoor Wi-Fi demand is armed")
        syncWifiPendingIntentWake(appCtx)
        syncOutdoorWifiDemand(appCtx)
    }

    /** Legacy entry point kept for compatibility with [DashAutoConnectReceiver]. */
    fun onBleIgnitionSighting(context: Context) {
        onBleProximityHint(context, BLE_PROXIMITY_RSSI_DBM, 1)
    }

    /**
     * Outdoor-only `TYPE_SIGNIFICANT_MOTION` DSP wake.
     * Returns immediately unless in [ConnectivityState.OUTDOOR_ARMED].
     */
    private fun onSignificantMotionWake(appCtx: Context) {
        if (!DashPrefs.wirelessAutoConnect(appCtx)) return
        if (currentConnectivityState(appCtx) != ConnectivityState.OUTDOOR_ARMED) {
            releaseOutdoorWifiDemand()
            return
        }
        val now = System.currentTimeMillis()
        if (isBgFailureBudgetExhausted(appCtx, now)) return
        if (lastSessionEndMs > 0L && now - lastSessionEndMs < SESSION_END_COOLDOWN_MS) return
        if (lastMotionWakeMs > 0L && now - lastMotionWakeMs < MOTION_WAKE_COOLDOWN_MS) return
        lastMotionWakeMs = now
        activeWakeWindowUntilMs = maxOf(activeWakeWindowUntilMs, now + ACTIVE_WAKE_WINDOW_MS)

        Log.i(TAG, "Outdoor significant motion → ensuring untrusted Wi-Fi demand is armed")
        syncOutdoorWifiDemand(appCtx)
        syncWifiPendingIntentWake(appCtx)
        if (!isCurrentlyOnBikeWifi(appCtx)) {
            sync(appCtx, forceReset = false)
        }
        checkActiveWifiAndAutoConnect(appCtx)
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

    /** Trigger a quota-throttled Wi-Fi scan right after acquiring non-internet Wi-Fi demand. */
    fun nudgeBackgroundWifiScan(context: Context) {
        val appCtx = context.applicationContext
        scanExecutor.execute {
            triggerThrottledBackgroundWifiScan(appCtx)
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
            WifiArmJobService.cancel(appCtx)
            releaseOutdoorWifiDemand()
            releasePocketWifiDemand()
            return "Off · manual or in-app connect only"
        }

        val cfg = DashConfig.get(appCtx)
        val ssid = cfg.ssid
        if (ssid.isBlank()) {
            releaseOutdoorWifiDemand()
            return "Active · passive watcher waiting for first ${cfg.ssidPrefix}* pairing"
        }

        val rev = DashPrefs.suggestionRevision(appCtx)
        val signature = "$ssid|rev$rev|untrusted_v2"

        // Fast idempotency check: if we already registered this exact suggestion, don't touch WifiManager!
        if (!forceReset && lastSyncedSignature == signature) {
            syncOutdoorWifiDemand(appCtx)
            syncWifiPendingIntentWake(appCtx)
            return "Active · OS auto-joins $ssid (untrusted suggestion)"
        }

        return try {
            val w = wifi(appCtx)
            // Safety guard: never modify suggestions while actively connected to the bike's Wi-Fi
            if (!forceReset && isCurrentlyOnBikeWifi(appCtx)) {
                Log.d(TAG, "Currently connected to bike Wi-Fi '$ssid' — deferring suggestion update")
                return "Active · OS auto-joins $ssid (untrusted suggestion)"
            }

            if (!forceReset && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val existing = runCatching { w.networkSuggestions }.getOrNull().orEmpty()
                val exactMatch = existing.any {
                    it.ssid == ssid && it.isUntrusted && !it.isAppInteractionRequired
                }
                if (exactMatch) {
                    lastSyncedSignature = signature
                    syncOutdoorWifiDemand(appCtx)
                    syncWifiPendingIntentWake(appCtx)
                    Log.d(TAG, "Untrusted WifiNetworkSuggestion already active for '$ssid' — skipping re-register")
                    return "Active · OS auto-joins $ssid (untrusted suggestion)"
                }
            }

            val activeSuggestions = buildSuggestions(ssid, cfg.password)
            // In-place update on Android 11+ (WifiNetworkSuggestion.equals excludes trust/priority/passphrase
            // and preserves user's auto-join preference). Only remove obsolete SSIDs if needed.
            val status = w.addNetworkSuggestions(activeSuggestions)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val post = runCatching { w.networkSuggestions }.getOrNull().orEmpty()
                val obsolete = post.filter { it.ssid != ssid }
                if (obsolete.isNotEmpty()) {
                    runCatching { w.removeNetworkSuggestions(obsolete) }
                }
                val hasUntrusted = post.any { it.ssid == ssid && it.isUntrusted }
                if (!hasUntrusted && forceReset) {
                    runCatching { w.removeNetworkSuggestions(emptyList()) }
                    w.addNetworkSuggestions(activeSuggestions)
                }
            }
            if (status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS ||
                status == WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_DUPLICATE
            ) {
                lastSyncedSignature = signature
                syncOutdoorWifiDemand(appCtx)
                syncWifiPendingIntentWake(appCtx)
                Log.i(TAG, "Untrusted WifiNetworkSuggestion active for '$ssid' (rev=$rev)")
                "Active · OS auto-joins $ssid (untrusted suggestion)"
            } else {
                Log.w(TAG, "addNetworkSuggestions status=$status")
                "Active · passive Wi-Fi watcher enabled for $ssid"
            }
        } catch (e: Exception) {
            Log.w(TAG, "sync failed: ${e.message}")
            "Active · passive Wi-Fi watcher enabled"
        }
    }

    /** Human-readable Android 12+ (API 31+) suggestion user approval status label. */
    fun suggestionApprovalLabel(status: Int): String = when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S -> "Registered (API < 31)"
        status == WifiManager.STATUS_SUGGESTION_APPROVAL_APPROVED_BY_USER -> "Approved"
        status == WifiManager.STATUS_SUGGESTION_APPROVAL_APPROVED_BY_CARRIER_PRIVILEGE -> "Carrier-approved"
        status == WifiManager.STATUS_SUGGESTION_APPROVAL_PENDING -> "Waiting for Android approval"
        status == WifiManager.STATUS_SUGGESTION_APPROVAL_REJECTED_BY_USER -> "Rejected in Android Settings"
        else -> "Unknown"
    }

    @SuppressLint("MissingPermission")
    fun clearSuggestions(context: Context) {
        val appCtx = context.applicationContext
        lastSyncedSignature = null
        val w = wifi(appCtx)
        runCatching {
            // Passing emptyList() tells Android WifiManager to remove ALL suggestions added by this app.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                w.removeNetworkSuggestions(emptyList(), WifiManager.ACTION_REMOVE_SUGGESTION_DISCONNECT)
            } else {
                w.removeNetworkSuggestions(emptyList())
            }
        }
    }

    /**
     * Audited 11-step pairing reset ("Reset WayDash Pairing"):
     *  1. Invalidate automatic connection generations & cancel departure job
     *  2. Release current and persisted legacy PendingIntent Wi-Fi demand requests
     *  3. Stop BLE scanning and motion triggers
     *  4. Release outdoor & pocket Wi-Fi demand callbacks and wake locks
     *  5. Remove all WayDash Wi-Fi suggestions (`emptyList()`)
     *  6. Optionally disassociate Wi-Fi CompanionDeviceManager associations
     *  7. Clear local pairing credentials, saved-SSID flag, failure budgets, and bump revision.
     */
    fun resetAllWifiState(context: Context, disassociateCompanion: Boolean = true) {
        val appCtx = context.applicationContext
        notifySelfLeaseReleased()
        WifiArmJobService.cancel(appCtx)
        disarmWifiPendingIntentWake(appCtx)
        disarmBleIgnitionWake(appCtx)
        disarmMotionPocketWake(appCtx)
        releasePocketWifiDemand()
        releaseOutdoorWifiDemand()
        releasePocketWakeLock()
        clearSuggestions(appCtx)
        if (disassociateCompanion) {
            DashWifiCompanionHelper.disassociateAll(appCtx)
        }
        val cfg = DashConfig.get(appCtx)
        cfg.forgetDash()
        cfg.password = DashConfig.DEFAULT_PASSWORD
        cfg.ssidPrefix = DashConfig.DEFAULT_PREFIX
        DashPrefs.setWifiSavedSsid(appCtx, "")
        DashPrefs.bumpSuggestionRevision(appCtx)
        lastSyncedSignature = null
        lastBleFilterSignature = null
        lastTriggeredScanTimestampUs = 0L
        lastAutoTriggerMs = 0L
        lastMotionWakeMs = 0L
        lastScreenOnScanMs = 0L
        lastPassiveScanReadMs = 0L
        activeWakeWindowUntilMs = 0L
        clearFailureBudgetForExplicitRide(appCtx)
        synchronized(networkCheckSync) { lastNetworkCheckMs.clear() }
        Log.i(TAG, "Reset all WayDash Wi-Fi pairing state, suggestions, requests, and companion associations")
        sync(appCtx, forceReset = false)
    }

    /**
     * Optimal Android 17 untrusted suggestion (API 30+):
     * `setUntrusted(true)` + `setCredentialSharedWithUser(false)` avoids Android's normal
     * internet-validation path (`NetworkMonitorUtils`) so the offline `RE_*` AP is never
     * penalized/disabled as "No internet". On API 29, falls back to basic suggestion.
     */
    private fun buildSuggestions(ssid: String, password: String): List<WifiNetworkSuggestion> {
        val builder = WifiNetworkSuggestion.Builder()
            .setSsid(ssid)
            .setIsAppInteractionRequired(false)
            .setIsUserInteractionRequired(false)
        if (password.isNotBlank()) builder.setWpa2Passphrase(password)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder
                .setUntrusted(true)
                .setCredentialSharedWithUser(false)
                .setIsInitialAutojoinEnabled(true)
        }
        return listOf(builder.build())
    }

    /**
     * Experimental outdoor-only hardware BLE `PendingIntent` proximity hint for JioTag 2 / Google
     * Find Hub (`0xFEAA` service data frames `0x40`/`0x41`, immune to 1024s MAC rotation).
     *
     * Armed ONLY when:
     *  • User explicitly enabled [DashPrefs.AutoConnectMode.EXPERIMENTAL_BLE]
     *  • Device is in [ConnectivityState.OUTDOOR_ARMED] (0% drain indoors on Home Wi-Fi)
     *
     * Uses `ScanFilter.setServiceData(0xFEAA, 0x40, mask 0xFE)` (NOT `setServiceUuid`, which
     * misses Find Hub AD type `0x16` packets!) and sets hardware controller `setRssiThreshold(-75)`
     * on API 36.1+ so approaching from `-92 dBm` doesn't consume `FIRST_MATCH` prematurely.
     */
    @SuppressLint("MissingPermission")
    fun syncBleIgnitionWake(context: Context, forceRearm: Boolean = false) {
        val appCtx = context.applicationContext
        val mode = DashPrefs.autoConnectMode(appCtx)
        if (mode != DashPrefs.AutoConnectMode.EXPERIMENTAL_BLE ||
            currentConnectivityState(appCtx) != ConnectivityState.OUTDOOR_ARMED
        ) {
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

        // 1. Google Find Hub / JioTag 2 Service Data (AD type 0x16, UUID 0xFEAA, frame 0x40/0x41)
        filters += ScanFilter.Builder()
            .setServiceData(UUID_GOOGLE_FMDN, byteArrayOf(0x40), byteArrayOf(0xFE.toByte()))
            .build()
        sigParts += "fmdn:0xFEAA:0x40/0xFE"

        // 2. Optional static MAC if user paired a static-address tag in BikeTrackerManager
        val pairedTagMac = runCatching {
            BikeTrackerManager.get(appCtx).state.value.pairedTagMac.trim().uppercase()
        }.getOrDefault("")
        if (BluetoothAdapter.checkBluetoothAddress(pairedTagMac)) {
            filters += ScanFilter.Builder().setDeviceAddress(pairedTagMac).build()
            sigParts += "tag:$pairedTagMac"
        }

        val sig = sigParts.sorted().joinToString("|")
        if (!forceRearm && sig == lastBleFilterSignature) return

        try {
            val settingsBuilder = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .setReportDelay(0L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                settingsBuilder
                    .setCallbackType(ScanSettings.CALLBACK_TYPE_FIRST_MATCH)
                    .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                    .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
            }
            if (Build.VERSION.SDK_INT >= 36 && Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) {
                settingsBuilder.setRssiThreshold(BLE_PROXIMITY_RSSI_DBM)
            }
            val pi = buildBleWakePendingIntent(appCtx)
            runCatching { scanner.stopScan(pi) }
            val err = scanner.startScan(filters, settingsBuilder.build(), pi)
            if (err == 0) {
                lastBleFilterSignature = sig
                Log.i(TAG, "Armed outdoor Find Hub / JioTag 2 BLE hint (${filters.size} filter(s), rssi>=$BLE_PROXIMITY_RSSI_DBM)")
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
        val intent = Intent(appCtx, DashInternalWakeReceiver::class.java).apply {
            action = DashInternalWakeReceiver.ACTION_BLE_BIKE_WAKE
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
                            // Zero-cost at home/office (validated internet Wi-Fi releases outdoor demand
                            // and returns immediately); outdoors (parking lot / 5G), pre-demands
                            // non-internet Wi-Fi and triggers a throttled scan so RE_* joins on screen wake.
                            scanExecutor.execute {
                                if (isConnectedToValidatedInternetWifi(appCtx)) {
                                    releaseOutdoorWifiDemand()
                                    return@execute
                                }
                                syncOutdoorWifiDemand(appCtx)
                                val stage = DashViewModel.getInstance(appCtx).ui.value.stage
                                if (stage == ConnStage.STREAMING || stage == ConnStage.AUTH) return@execute
                                val now = System.currentTimeMillis()
                                val manualCool = lastManualDisconnectMs > 0L && now - lastManualDisconnectMs < MANUAL_DISCONNECT_COOLDOWN_MS
                                val sessionCool = lastSessionEndMs > 0L && now - lastSessionEndMs < SESSION_END_COOLDOWN_MS
                                if (stage != ConnStage.WIFI &&
                                    !isCurrentlyOnBikeWifi(appCtx) &&
                                    !manualCool &&
                                    !sessionCool &&
                                    now - lastScreenOnScanMs >= SCREEN_ON_SCAN_COOLDOWN_MS
                                ) {
                                    lastScreenOnScanMs = now
                                    activeWakeWindowUntilMs = maxOf(activeWakeWindowUntilMs, now + 35_000L)
                                    acquirePocketWifiDemand(appCtx, 32_000L)
                                    triggerThrottledBackgroundWifiScan(appCtx)
                                }
                                checkActiveWifiAndAutoConnect(appCtx)
                                if (DashConfig.get(appCtx).ssid.isNotBlank()) {
                                    checkScanAndAutoConnect(appCtx)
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
        val intent = Intent(appCtx, DashInternalWakeReceiver::class.java).apply {
            action = DashInternalWakeReceiver.ACTION_WIFI_NET_AVAILABLE
            // Unique data URI per genuine registration avoids AOSP Issue 546793419 where
            // ConnectivityService's post-delivery releasePendingNetworkRequest cancels a
            // re-registered filterEquals Intent.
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
     * Registers an OS-managed `ConnectivityManager.requestNetwork(outdoorRequest, PendingIntent)`
     * that creates REAL untrusted Wi-Fi demand inside `system_server` and survives app process
     * death / Deep Doze with 0% CPU wake lock.
     *
     * Armed STRICTLY in [ConnectivityState.OUTDOOR_ARMED] (never while on Home Wi-Fi or
     * [ConnectivityState.WIFI_OCCUPIED], which would trigger an immediate wakeup loop).
     * Persists the active sequence in [DashPrefs] so orphan requests from a prior process can be
     * cleanly released via `releaseNetworkRequest(pi)`.
     */
    @SuppressLint("MissingPermission")
    fun syncWifiPendingIntentWake(context: Context, forceRearm: Boolean = false) {
        val appCtx = context.applicationContext
        val enabled = DashPrefs.wirelessAutoConnect(appCtx)
        val hasSsid = DashConfig.get(appCtx).ssid.isNotBlank()
        val now = System.currentTimeMillis()
        if (!enabled || !hasSsid || isBgFailureBudgetExhausted(appCtx, now) || now < selfReleasedLeaseUntilMs) {
            disarmWifiPendingIntentWake(appCtx)
            return
        }
        val state = currentConnectivityState(appCtx)
        if (state != ConnectivityState.OUTDOOR_ARMED) {
            // Never arm broad requestNetwork(PI) while ANY Wi-Fi is connected (INDOOR_QUIET,
            // WIFI_OCCUPIED, or DASH_SESSION) — prevents immediate wakeup loop!
            if (state == ConnectivityState.INDOOR_QUIET) {
                WifiArmJobService.scheduleWhenOnWifi(appCtx)
            }
            return
        }
        val persistedSeq = DashPrefs.activeWifiPendingIntentSeq(appCtx)
        if ((wifiPendingIntentRegistered || persistedSeq > 0) && !forceRearm) {
            wifiPendingIntentRegistered = true
            return
        }
        try {
            WifiArmJobService.cancel(appCtx)
            releaseAnyPersistedWifiPendingIntent(appCtx)
            val seq = DashPrefs.nextWifiPendingIntentSeq(appCtx)
            val req = buildOutdoorWifiDemandRequest()
            val pi = buildWifiWakePendingIntent(appCtx, seq)
            cm(appCtx).requestNetwork(req, pi)
            activeWifiPendingIntent = pi
            wifiPendingIntentRegistered = true
            DashPrefs.setActiveWifiPendingIntentSeq(appCtx, seq)
            Log.i(TAG, "Armed OS requestNetwork(untrusted, PI) in system_server (seq=$seq, OUTDOOR_ARMED)")
        } catch (e: Exception) {
            Log.w(TAG, "syncWifiPendingIntentWake failed: ${e.message}")
        }
    }

    private fun releaseAnyPersistedWifiPendingIntent(appCtx: Context) {
        val connMgr = cm(appCtx)
        activeWifiPendingIntent?.let { oldPi ->
            runCatching { connMgr.releaseNetworkRequest(oldPi) }
            runCatching { connMgr.unregisterNetworkCallback(oldPi) }
        }
        val persistedSeq = DashPrefs.activeWifiPendingIntentSeq(appCtx)
        if (persistedSeq > 0) {
            val legacyPi = buildWifiWakePendingIntent(appCtx, persistedSeq)
            runCatching { connMgr.releaseNetworkRequest(legacyPi) }
            runCatching { connMgr.unregisterNetworkCallback(legacyPi) }
        }
        activeWifiPendingIntent = null
        wifiPendingIntentRegistered = false
        DashPrefs.setActiveWifiPendingIntentSeq(appCtx, 0)
    }

    private fun disarmWifiPendingIntentWake(appCtx: Context) {
        WifiArmJobService.cancel(appCtx)
        releaseAnyPersistedWifiPendingIntent(appCtx)
    }

    /**
     * Monitors the system default network (5G/LTE vs Home Wi-Fi) independently of Wi-Fi callbacks
     * so leaving Home Wi-Fi — even into an underground garage with no cellular — reconciles
     * `OUTDOOR_ARMED` immediately while the process is alive.
     */
    @SuppressLint("MissingPermission")
    private fun registerDefaultNetworkWatcher(appCtx: Context) {
        if (defaultNetworkCallbackRegistered) return
        try {
            cm(appCtx).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (isTrustedValidatedInternetCapabilities(caps)) {
                        scanExecutor.execute {
                            DashPrefs.clearBgFailures(appCtx)
                            releaseOutdoorWifiDemand()
                            disarmWifiPendingIntentWake(appCtx)
                            disarmBleIgnitionWake(appCtx)
                            disarmMotionPocketWake(appCtx)
                            if (DashPrefs.wirelessAutoConnect(appCtx)) {
                                WifiArmJobService.scheduleWhenOnWifi(appCtx)
                            }
                        }
                    }
                }
                override fun onLost(network: Network) {
                    scanExecutor.schedule({
                        reconcileAfterWifiLoss(appCtx)
                    }, 1500L, TimeUnit.MILLISECONDS)
                }
            })
            defaultNetworkCallbackRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "registerDefaultNetworkWatcher failed: ${e.message}")
        }
    }

    /**
     * Registers a zero-battery passive [ConnectivityManager.NetworkCallback] for Wi-Fi networks
     * (including untrusted/non-internet hotspots like the Tripper Dash) plus a runtime
     * [WifiManager.NETWORK_STATE_CHANGED_ACTION] receiver.
     */
    @SuppressLint("MissingPermission")
    fun registerPassiveNetworkWatcher(context: Context) {
        val appCtx = context.applicationContext
        if (!networkCallbackRegistered) {
            try {
                val req = buildOutdoorWifiDemandRequest()
                val cb = object : ConnectivityManager.NetworkCallback() {
                    // No FLAG_INCLUDE_LOCATION_INFO: avoids location indicators/wakeups on home Wi-Fi.
                    override fun onAvailable(network: Network) {
                        scheduleNetworkCheck(appCtx, network)
                    }
                    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                        if (isTrustedValidatedInternetCapabilities(caps)) {
                            scanExecutor.execute {
                                DashPrefs.clearBgFailures(appCtx)
                                releaseOutdoorWifiDemand()
                                disarmWifiPendingIntentWake(appCtx)
                                disarmBleIgnitionWake(appCtx)
                                disarmMotionPocketWake(appCtx)
                                if (DashPrefs.wirelessAutoConnect(appCtx)) {
                                    WifiArmJobService.scheduleWhenOnWifi(appCtx)
                                }
                            }
                        } else {
                            scheduleNetworkCheck(appCtx, network)
                        }
                    }
                    override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                        scheduleNetworkCheck(appCtx, network, bypassDebounce = hasDashSubnetLinkProperties(lp))
                    }
                    override fun onLost(network: Network) {
                        scanExecutor.schedule({
                            reconcileAfterWifiLoss(appCtx)
                        }, 1500L, TimeUnit.MILLISECONDS)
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
                            if (isConnectedToValidatedInternetWifi(appCtx)) {
                                releaseOutdoorWifiDemand()
                                disarmBleIgnitionWake(appCtx)
                            } else {
                                scheduleNetworkCheck(appCtx, null)
                            }
                            if (!isAnyWifiConnected(appCtx)) {
                                scanExecutor.schedule({
                                    reconcileAfterWifiLoss(appCtx)
                                }, 1500L, TimeUnit.MILLISECONDS)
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

    private fun scheduleNetworkCheck(
        appCtx: Context,
        network: Network?,
        bypassDebounce: Boolean = false,
    ) {
        val stage = runCatching { DashViewModel.getInstance(appCtx).ui.value.stage }.getOrNull()
        if (stage == ConnStage.STREAMING) return
        val inProgress = stage == ConnStage.WIFI || stage == ConnStage.AUTH
        if (!inProgress) {
            // Skip trusted validated internet Wi-Fi (Home/Office) — never skip untrusted networks
            // even when Android 17 NetworkMonitor marks them VALIDATED after skipping internet check.
            if (network != null) {
                val caps = runCatching { cm(appCtx).getNetworkCapabilities(network) }.getOrNull()
                if (isTrustedValidatedInternetCapabilities(caps)) return
            }
            if (!bypassDebounce) {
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
        }
        scanExecutor.execute {
            checkActiveWifiAndAutoConnect(
                appCtx,
                candidateNetwork = network,
                afterValidationDelay = bypassDebounce,
            )
        }
        // Fast follow-ups once DHCP assigns 192.168.1.x and non-internet status settles
        // (covers slower 2.5–5s Tripper DHCP handshakes as well as instant unredacted SSIDs).
        for (delayMs in longArrayOf(500L, 1500L, 3200L, 5500L)) {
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
        if (!fromForeground && !inProgress && isBgFailureBudgetExhausted(appCtx, now)) return
        if (!inProgress && !shouldAllowAutoConnect(
                wirelessAutoEnabled = DashPrefs.wirelessAutoConnect(appCtx),
                nowMs = now,
                lastManualDisconnectMs = maxOf(lastManualDisconnectMs, DashPrefs.manualDisconnectMs(appCtx)),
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
            // Only match UNTRUSTED networks (never trusted residential 192.168.1.1 routers!) on the
            // Tripper subnet; DashAuth still cryptographically verifies the Tripper peer before streaming.
            if (cfg.ssid.isNotBlank() &&
                (afterValidationDelay || fromForeground) &&
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)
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
                        val now = System.currentTimeMillis()
                        val onValidatedWifi = isConnectedToValidatedInternetWifi(appCtx)
                        val hasPairedSsid = DashConfig.get(appCtx).ssid.isNotBlank()
                        if (!shouldReadPassiveScanResults(
                                wirelessAutoEnabled = DashPrefs.wirelessAutoConnect(appCtx),
                                stage = stage,
                                onValidatedInternetWifi = onValidatedWifi,
                                hasPairedSsid = hasPairedSsid,
                                nowMs = now,
                                activeWakeWindowUntilMs = activeWakeWindowUntilMs,
                                lastReadMs = lastPassiveScanReadMs,
                            )
                        ) return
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
            // Crucial on Android 12–16: demand non-internet Wi-Fi BEFORE handing off so Android's
            // WifiNetworkSelector actually joins RE_* over active 5G/LTE instead of skipping it!
            if (!isCurrentlyOnBikeWifi(appCtx)) {
                acquirePocketWifiDemand(appCtx, POCKET_WIFI_DEMAND_MS)
            }
            Log.i(TAG, "Fresh bike hotspot '$foundSsid' detected (<20s old) → triggering background auto-connect")
            vm.autoConnectFromBackground()
        } else if (stage == ConnStage.WIFI) {
            vm.nudgeBackgroundWifiCheck()
        }
    }
}

