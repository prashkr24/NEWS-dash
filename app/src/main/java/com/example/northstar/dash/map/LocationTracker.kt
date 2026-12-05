package com.example.northstar.dash.map

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.northstar.util.Dbg
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** GPS + Fused position via LocationManager (no Play Services SDK dependency). */
class LocationTracker(context: Context) {
    companion object {
        private const val TAG = "LocationTracker"
        // While a high-accuracy GPS/Fused fix is younger than this, ignore coarse NETWORK fixes.
        private const val GPS_STALE_MS = 8_000L
        private const val ACTIVE_POLL_COOLDOWN_MS = 4_500L
    }

    private val appCtx = context.applicationContext
    private val lm = appCtx.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private val _location = MutableStateFlow<Location?>(null)
    val location = _location.asStateFlow()

    @Volatile var lastFixWallMs: Long = 0L
        private set
    @Volatile private var lastActivePollMs: Long = 0L

    private val listener = LocationListener { loc ->
        ingestCandidate(loc)
    }

    private fun ingestCandidate(loc: Location?) {
        if (loc == null) return
        val cur = _location.value
        if (acceptFix(cur, loc)) {
            _location.value = loc
            lastFixWallMs = System.currentTimeMillis()
            Dbg.d(TAG) { "fix ${loc.provider} acc=${loc.accuracy} (${loc.latitude},${loc.longitude})" }
        } else {
            Log.d(TAG, "REJECT ${loc.provider} acc=${loc.accuracy} dt=${loc.time - (cur?.time ?: 0)}ms")
        }
    }

    private fun isHighPrecisionFix(loc: Location): Boolean {
        val p = loc.provider
        if (p == LocationManager.GPS_PROVIDER) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            p == LocationManager.FUSED_PROVIDER &&
            loc.accuracy <= 40f
        ) return true
        return false
    }

    /**
     * Decide whether [loc] should replace [cur]. This is the FIRST line against teleport/jitter:
     * a clean fix stream is what the camera smoothing and predictor assume.
     *  - High-precision GPS / FUSED fixes win over coarse cell-tower NETWORK fixes while fresh.
     *  - Physically impossible jumps (>306 km/h sustained) are dropped outright.
     *  - Accuracy-+speed-aware outlier gate: a jump well beyond what our speed and the two fixes'
     *    error radii can explain is a GPS glitch — reject it so it never reaches the map. Recovers
     *    after a few rejects (or a long gap) so a real reposition still resyncs.
     */
    private fun acceptFix(cur: Location?, loc: Location): Boolean {
        if (cur == null) { rejectStreak = 0; return true }
        val highPrecNew = isHighPrecisionFix(loc)
        val highPrecCur = isHighPrecisionFix(cur)
        if (!highPrecNew && highPrecCur &&
            loc.time - cur.time < GPS_STALE_MS &&
            loc.accuracy > cur.accuracy + 15f
        ) return false
        if (loc.time < cur.time) return false
        val dt = (loc.time - cur.time) / 1000.0
        val jump = cur.distanceTo(loc)
        // Hard cap: nothing on this bike sustains 85 m/s — that's a corrupt fix.
        if (dt > 0 && jump > 200f && jump / dt > 85.0) return reject()
        // Outlier gate (skipped for long gaps, which legitimately cover ground, and after a few
        // rejects so we resync to a real reposition instead of freezing on the wrong spot).
        if (dt in 0.0..6.0 && rejectStreak < 3) {
            val plausibleSpeed = maxOf(cur.speed, loc.speed).coerceAtLeast(1f) // m/s, floored
            val expected = plausibleSpeed * dt
            val noise = (loc.accuracy + cur.accuracy)                          // combined error radius
            val gate = expected + noise * 1.5 + 12f                            // allowed displacement
            if (jump > gate && jump > 25f) return reject()
        }
        rejectStreak = 0
        return true
    }

    // Consecutive outlier rejects — bounded so a genuine reposition can't lock the marker out.
    private var rejectStreak = 0
    private fun reject(): Boolean { rejectStreak++; return false }

    @Volatile private var running = false

    /** Pick the freshest, most accurate last-known location across FUSED, GPS, and NETWORK. */
    @SuppressLint("MissingPermission")
    private fun bestLastKnown(): Location? {
        val candidates = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { lm.getLastKnownLocation(LocationManager.FUSED_PROVIDER) }.getOrNull()?.let { add(it) }
            }
            runCatching { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull()?.let { add(it) }
            runCatching { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull()?.let { add(it) }
            runCatching { lm.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER) }.getOrNull()?.let { add(it) }
        }
        val now = System.currentTimeMillis()
        // Prefer any recent (<60s) accurate fix; otherwise pick the newest overall.
        return candidates
            .filter { now - it.time in -5_000L..60_000L }
            .minByOrNull { it.accuracy }
            ?: candidates.maxByOrNull { it.time }
    }

    /** Requires ACCESS_FINE_LOCATION or ACCESS_COARSE_LOCATION at runtime; no-ops without it. */
    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        try {
            val seed = bestLastKnown()
            if (seed != null) {
                _location.value = seed
                if (System.currentTimeMillis() - seed.time < 60_000L) {
                    lastFixWallMs = System.currentTimeMillis()
                }
            }
            subscribeProviders()
            running = true
            Log.i(TAG, "Location updates started (API=${Build.VERSION.SDK_INT})")
        } catch (e: SecurityException) {
            Log.w(TAG, "Location permission missing — GPS disabled")
        } catch (e: Exception) {
            Log.w(TAG, "GPS start failed: ${e.message}")
        }
    }

    /**
     * Re-binds location providers after FGS upgrades to `FOREGROUND_SERVICE_TYPE_LOCATION` so
     * Android 14–16 lifts any background throttling that applied before the upgrade.
     */
    @SuppressLint("MissingPermission")
    fun restartSubscriptions() {
        if (!running) {
            start()
            return
        }
        runCatching {
            lm.removeUpdates(listener)
            subscribeProviders()
            Log.i(TAG, "Re-bound high-accuracy location providers after foreground FGS upgrade")
        }
    }

    @SuppressLint("MissingPermission")
    private fun subscribeProviders() {
        val mainExec = ContextCompat.getMainExecutor(appCtx)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Android 12–16: explicit LocationRequest with QUALITY_HIGH_ACCURACY and
            // maxUpdateDelayMillis=0 disables screen-off GNSS batching; FUSED_PROVIDER fuses
            // GNSS + inertial + Wi-Fi/cell inside the rider's pocket!
            val req = LocationRequest.Builder(500L)
                .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
                .setMinUpdateIntervalMillis(250L)
                .setMinUpdateDistanceMeters(0f)
                .setMaxUpdateDelayMillis(0L)
                .build()
            val providers = listOf(
                LocationManager.FUSED_PROVIDER,
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
            )
            for (provider in providers) {
                runCatching {
                    if (provider == LocationManager.FUSED_PROVIDER || lm.isProviderEnabled(provider)) {
                        lm.requestLocationUpdates(provider, req, mainExec, listener)
                    }
                }
            }
        } else {
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                if (lm.isProviderEnabled(provider)) {
                    lm.requestLocationUpdates(provider, 500L, 0f, listener, Looper.getMainLooper())
                }
            }
        }
    }

    /**
     * Actively nudges Android's location stack if screen-off GNSS paused callbacks (for example,
     * when stopped at a traffic signal or immediately after locking the screen).
     */
    @SuppressLint("MissingPermission")
    fun refreshIfStale(maxAgeMs: Long = 3_500L) {
        if (!running) return
        val now = System.currentTimeMillis()
        if (lastFixWallMs > 0L && now - lastFixWallMs < maxAgeMs) return
        if (now - lastActivePollMs < ACTIVE_POLL_COOLDOWN_MS) return
        lastActivePollMs = now

        // 1. Check if OS already cached a fresher fix in FUSED/GPS/PASSIVE without firing listener
        bestLastKnown()?.let { cached ->
            val cur = _location.value
            if (cur == null || cached.time > cur.time) {
                ingestCandidate(cached)
            }
        }

        // 2. Request an explicit one-shot current fix on API 30+ to wake screen-off GNSS
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val mainExec = ContextCompat.getMainExecutor(appCtx)
            val primaryProvider = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                LocationManager.FUSED_PROVIDER
            } else {
                LocationManager.GPS_PROVIDER
            }
            runCatching {
                lm.getCurrentLocation(primaryProvider, null, mainExec) { fresh ->
                    if (fresh != null) ingestCandidate(fresh)
                }
            }
        }
    }

    fun stop() {
        if (!running) return
        runCatching { lm.removeUpdates(listener) }
        running = false
    }

    /** Best last-known fix without starting updates (for routing before connecting). */
    @SuppressLint("MissingPermission")
    fun lastKnown(): Location? = try {
        _location.value ?: bestLastKnown()
    } catch (e: Exception) {
        null
    }
}
