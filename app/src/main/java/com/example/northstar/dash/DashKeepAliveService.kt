package com.example.northstar.dash

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.example.northstar.MainActivity
import com.example.northstar.R

/**
 * Foreground service that keeps Northstar streaming to the dash while the
 * phone screen is OFF — the whole reason this app exists.
 *
 * It does NOT own the streaming pipeline (that stays in DashViewModel, which
 * survives Activity onStop). Its job is purely to stop Android from freezing
 * the process:
 *   • PARTIAL_WAKE_LOCK  — CPU keeps running the 4 Hz encoder/RTP loop with
 *     the screen off (otherwise Doze suspends the coroutine → dash times out).
 *   • WifiLock (LOW_LATENCY / HIGH_PERF) — stops WiFi power-save from tearing
 *     down the WifiNetworkSpecifier link to the Tripper hotspot.
 *   • Ongoing notification — required for a foreground service; also lets the
 *     rider re-open the app.
 */
class DashKeepAliveService : Service() {
    companion object {
        private const val TAG          = "DashKeepAlive"
        private const val CHANNEL_ID   = "northstar_dash"
        private const val NOTIF_ID     = 4701
        const val ACTION_START = "com.example.northstar.DASH_START"
        const val ACTION_STOP  = "com.example.northstar.DASH_STOP"
        const val ACTION_USER_DISCONNECT = "com.example.northstar.DASH_USER_DISCONNECT"
        private const val EXTRA_FROM_BG = "from_background"
        private const val EXTRA_NEED_LOCATION = "need_location"

        @Volatile var isRunning = false
            private set
        @Volatile var hasLocationFgsType = false
            private set
        @Volatile private var wantRunning = false
        @Volatile private var activeInstance: DashKeepAliveService? = null
        @Volatile private var currentTitle = "WayDash — linking to Tripper Dash…"
        @Volatile private var currentText = "Connecting Wi-Fi & authenticating Dash"

        // Process-level locks: held only during an active Dash session (never while idle).
        // MulticastLock is critical on primary STA so Qualcomm APF does not drop Tripper's
        // 192.168.1.255:2002 UDP broadcast ACKs when the screen is OFF.
        private val fallbackLockSync = Any()
        private var fallbackWakeLock: PowerManager.WakeLock? = null
        private var fallbackMulticastLock: WifiManager.MulticastLock? = null

        fun acquireSessionLocks(context: Context) {
            val appCtx = context.applicationContext
            synchronized(fallbackLockSync) {
                runCatching {
                    if (fallbackWakeLock?.isHeld != true) {
                        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as PowerManager
                        fallbackWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "northstar:dash-session").apply {
                            setReferenceCounted(false)
                            acquire(3 * 60 * 60 * 1000L)
                        }
                    }
                }
                runCatching {
                    val wm = appCtx.getSystemService(Context.WIFI_SERVICE) as WifiManager
                    if (fallbackMulticastLock?.isHeld != true) {
                        fallbackMulticastLock = wm.createMulticastLock("northstar:dash-session-bcast").apply {
                            setReferenceCounted(false)
                            acquire()
                        }
                    }
                }
            }
        }

        fun releaseSessionLocks() {
            synchronized(fallbackLockSync) {
                runCatching { if (fallbackWakeLock?.isHeld == true) fallbackWakeLock?.release() }
                runCatching { if (fallbackMulticastLock?.isHeld == true) fallbackMulticastLock?.release() }
                fallbackWakeLock = null
                fallbackMulticastLock = null
            }
        }

        fun start(
            context: Context,
            fromBackground: Boolean = false,
            needLocation: Boolean = !fromBackground,
        ): Boolean {
            val appCtx = context.applicationContext
            wantRunning = true
            currentTitle = "WayDash — linking to Tripper Dash…"
            currentText = "Connecting Wi-Fi & authenticating Dash"
            val i = Intent(appCtx, DashKeepAliveService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_FROM_BG, fromBackground)
                .putExtra(EXTRA_NEED_LOCATION, needLocation)
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) appCtx.startForegroundService(i)
                else appCtx.startService(i)
                acquireSessionLocks(appCtx)
                true
            } catch (e: Exception) {
                val isBgDenied = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    e is android.app.ForegroundServiceStartNotAllowedException) || e is SecurityException
                Log.w(TAG, "startForegroundService denied/failed (bg=$fromBackground, denied=$isBgDenied): ${e.message}")
                wantRunning = false
                releaseSessionLocks()
                if (fromBackground && isBgDenied) {
                    postRideRecoveryNotification(appCtx)
                }
                false
            }
        }

        /**
         * Posts a tappable recovery notification when Android 17 blocks background FGS creation
         * (e.g., before Wi-Fi Companion association is granted). Tapping launches [RideConnectActivity]
         * with full foreground & While-In-Use (WIU) eligibility. Respects POST_NOTIFICATIONS.
         */
        private fun postRideRecoveryNotification(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) return
            runCatching {
                ensureChannelStatic(context)
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                val ridePi = PendingIntent.getActivity(
                    context,
                    4791,
                    Intent(context, RideConnectActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    Notification.Builder(context, CHANNEL_ID)
                else
                    @Suppress("DEPRECATION") Notification.Builder(context)
                val notif = builder
                    .setContentTitle("Tripper Dash Wi‑Fi Detected")
                    .setContentText("Tap to start WayDash ride & GPS projection")
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setAutoCancel(true)
                    .setContentIntent(ridePi)
                    .build()
                nm.notify(NOTIF_ID + 1, notif)
            }
        }

        /**
         * Promotes an active session's FGS to include `FOREGROUND_SERVICE_TYPE_LOCATION` once the
         * Dash handshake actually succeeds and GPS starts (so background Wi-Fi probes never trigger
         * Android's location indicator or hold a location FGS if the bike isn't there).
         */
        fun upgradeToLocation(context: Context) {
            if (!wantRunning || hasLocationFgsType) return
            val appCtx = context.applicationContext
            val i = Intent(appCtx, DashKeepAliveService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_FROM_BG, false)
                .putExtra(EXTRA_NEED_LOCATION, true)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) appCtx.startForegroundService(i)
                else appCtx.startService(i)
            }.onFailure { e ->
                Log.w(TAG, "upgradeToLocation skipped (${e.message})")
            }
        }

        fun updateStatus(context: Context, title: String, text: String) {
            if (!wantRunning) return
            currentTitle = title
            currentText = text
            val svc = activeInstance
            if (svc != null) {
                runCatching {
                    val nm = svc.getSystemService(NotificationManager::class.java)
                    nm.notify(NOTIF_ID, buildNotificationStatic(svc))
                }
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            wantRunning = false
            releaseSessionLocks()
            // Always call stopService unconditionally (don't gate on isRunning): if start() was just
            // called and onStartCommand hasn't run yet, skipping stopService would let the service
            // come up moments later and hold locks/location FGS with no active Dash session.
            runCatching {
                appCtx.stopService(Intent(appCtx, DashKeepAliveService::class.java))
            }
            runCatching {
                appCtx.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
            }
        }

        private fun ensureChannelStatic(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID, "Dash streaming", NotificationManager.IMPORTANCE_LOW
                    ).apply { description = "Keeps the map streaming to the Tripper Dash" }
                )
            }
        }

        private fun postFallbackNotification(context: Context) {
            runCatching {
                ensureChannelStatic(context)
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                nm.notify(NOTIF_ID, buildNotificationStatic(context))
            }
        }

        private fun buildNotificationStatic(context: Context): Notification {
            val open = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
            val disconnectIntent = PendingIntent.getService(
                context, 1,
                Intent(context, DashKeepAliveService::class.java).setAction(ACTION_USER_DISCONNECT),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                Notification.Builder(context, CHANNEL_ID)
            else
                @Suppress("DEPRECATION") Notification.Builder(context)

            val disconnectAction = Notification.Action.Builder(
                null, "Disconnect", disconnectIntent
            ).build()

            return builder
                .setContentTitle(currentTitle)
                .setContentText(currentText)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(disconnectAction)
                .build()
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_USER_DISCONNECT -> {
                wantRunning = false
                com.example.northstar.dash.FastReconnectManager.notifyManualDisconnect()
                com.example.northstar.viewmodel.DashViewModel.getInstance(applicationContext).disconnect()
                isRunning = false
                hasLocationFgsType = false
                activeInstance = null
                releaseSessionLocks()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                wantRunning = false
                isRunning = false
                hasLocationFgsType = false
                activeInstance = null
                releaseSessionLocks()
                stopSelf()
                return START_NOT_STICKY
            }
            null -> {
                // Null intent = Android re-created the service on its own (e.g. after the process
                // was killed). The streaming pipeline lives in DashViewModel, which died with the
                // process, so there is no session to keep alive — holding a location FGS plus
                // wake/Wi-Fi locks here only drained GPS & battery with the app unused.
                Log.i(TAG, "System restart with no Dash session — stopping instead of holding GPS/locks")
                wantRunning = false
                isRunning = false
                hasLocationFgsType = false
                activeInstance = null
                releaseSessionLocks()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                if (!wantRunning) {
                    // stop() was called before this startForegroundService() intent was delivered.
                    // Satisfy Android O+'s foreground-start requirement briefly without acquiring
                    // locks or LOCATION FGS type, then tear down immediately.
                    Log.i(TAG, "Start intent arrived after stop() — exiting without acquiring locks")
                    runCatching {
                        ensureChannelStatic(this)
                        val notif = buildNotificationStatic(this)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                        } else {
                            startForeground(NOTIF_ID, notif)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                        } else {
                            @Suppress("DEPRECATION")
                            stopForeground(true)
                        }
                    }
                    isRunning = false
                    hasLocationFgsType = false
                    activeInstance = null
                    releaseSessionLocks()
                    stopSelf()
                    return START_NOT_STICKY
                }
                activeInstance = this
                val fromBg = intent?.getBooleanExtra(EXTRA_FROM_BG, false) == true
                val needLocation = intent?.getBooleanExtra(EXTRA_NEED_LOCATION, !fromBg) ?: !fromBg
                startForegroundLocks(fromBg, needLocation)
            }
        }
        // START_NOT_STICKY: never auto-resurrect without a live session (see null branch above).
        // A real ride re-starts the service explicitly via start() on (auto-)connect.
        return START_NOT_STICKY
    }

    private fun startForegroundLocks(fromBackground: Boolean, needLocation: Boolean) {
        ensureChannelStatic(this)
        val notif = buildNotificationStatic(this)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // Only request FOREGROUND_SERVICE_TYPE_LOCATION when GPS is actually needed
                // (foreground connect or once Dash auth succeeds in background); pure background
                // Wi-Fi probes stay CONNECTED_DEVICE-only so Android's location indicator never
                // lights up unless a real Dash session is active.
                val wantLoc = needLocation && hasLocationPermission()
                val primaryType = if (wantLoc) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                }
                try {
                    startForeground(NOTIF_ID, notif, primaryType)
                    hasLocationFgsType = wantLoc
                } catch (sec: SecurityException) {
                    // Fallback to CONNECTED_DEVICE if OS rejected LOCATION from background;
                    // onAppForegrounded() will automatically upgrade hasLocationFgsType to true
                    // if the rider opens the app.
                    Log.w(TAG, "FGS with LOCATION rejected (${sec.message}); falling back to CONNECTED_DEVICE")
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                    hasLocationFgsType = false
                }
            } else {
                startForeground(NOTIF_ID, notif)
                hasLocationFgsType = needLocation && hasLocationPermission()
            }
            isRunning = true
            acquireLocks()
            Log.i(TAG, "Foreground service up — wake+wifi+multicast locks held (fromBg=$fromBackground, locFgs=$hasLocationFgsType)")
        } catch (e: Exception) {
            isRunning = false
            hasLocationFgsType = false
            Log.e(TAG, "Foreground service start failed — fallback session locks remain active", e)
            com.example.northstar.util.Telemetry.recordNonFatal(e, "DashKeepAliveService.startForegroundLocks")
            stopSelf()
        }
    }

    private fun hasLocationPermission(): Boolean {
        val fine = checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val coarse = checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun acquireLocks() {
        releaseLocks()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "northstar:dash").apply {
            setReferenceCounted(false)
            // Bounded 3-hour max lease per session so a lock can never leak forever
            acquire(3 * 60 * 60 * 1000L)
        }

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        // Keep MulticastLock held during active streaming so Qualcomm APF on primary STA does not
        // drop Tripper Dash 192.168.1.255:2002 UDP broadcast ACKs while the screen is OFF.
        multicastLock = runCatching {
            wm.createMulticastLock("northstar:dash-bcast").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (multicastLock?.isHeld == true) multicastLock?.release() }
        wakeLock = null
        multicastLock = null
    }

    override fun onDestroy() {
        isRunning = false
        hasLocationFgsType = false
        if (activeInstance === this) activeInstance = null
        releaseLocks()
        Log.i(TAG, "Foreground service stopped — locks released")
        super.onDestroy()
    }
}
