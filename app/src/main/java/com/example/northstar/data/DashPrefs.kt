package com.example.northstar.data

import android.content.Context

/**
 * Small persistent store for dash view & v2 preferences that survive app close and
 * app upgrades. Backed by SharedPreferences.
 */
object DashPrefs {
    private const val PREFS = "dash_prefs"
    private const val KEY_ZOOM = "map_zoom"
    private const val KEY_AUTOCONNECT = "auto_connect"
    private const val KEY_WIRELESS_AA = "wireless_auto_connect"
    private const val KEY_TILTED_VIEW = "tilted_view"
    private const val KEY_UI_VERSION = "ui_version"
    private const val KEY_UNITS_KM = "units_km"
    private const val KEY_WIFI_SAVED_SSID = "wifi_saved_ssid"
    private const val KEY_AUTO_CONNECT_MODE = "auto_connect_mode"
    private const val KEY_WIFI_PI_SEQ = "wifi_pi_seq"
    private const val KEY_ACTIVE_WIFI_PI_SEQ = "active_wifi_pi_seq"
    private const val KEY_SUGGESTION_REV = "suggestion_rev"
    private const val KEY_BG_FAILURE_COUNT = "bg_failure_count"
    private const val KEY_BG_COOLDOWN_UNTIL_MS = "bg_cooldown_until_ms"
    private const val KEY_MANUAL_DISCONNECT_MS = "manual_disconnect_ms"

    /**
     * Operating mode for wireless auto-connect:
     *  • [BATTERY_SAVER]: Zero background demand, jobs, or BLE; explicit Ride Tile / Connect only.
     *  • [AUTOMATIC]: Untrusted Wi-Fi suggestion + outdoor-only active PendingIntent demand.
     *  • [EXPERIMENTAL_BLE]: Same as [AUTOMATIC] plus outdoor-only JioTag/Find Hub `0xFEAA` BLE hint.
     */
    enum class AutoConnectMode(val id: String) {
        BATTERY_SAVER("battery_saver"),
        AUTOMATIC("automatic"),
        EXPERIMENTAL_BLE("experimental_ble");

        companion object {
            fun fromId(id: String?): AutoConnectMode =
                entries.firstOrNull { it.id == id } ?: AUTOMATIC
        }
    }

    private const val ZOOM_MIN = 11
    private const val ZOOM_MAX = 20
    const val ZOOM_DEFAULT = 19

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun zoom(context: Context): Int =
        prefs(context).getInt(KEY_ZOOM, ZOOM_DEFAULT).coerceIn(ZOOM_MIN, ZOOM_MAX)

    fun setZoom(context: Context, zoom: Int) {
        prefs(context).edit().putInt(KEY_ZOOM, zoom.coerceIn(ZOOM_MIN, ZOOM_MAX)).apply()
    }

    /** Tilted 3D perspective view for navigation heading-up map. Default on. */
    fun tiltedView(context: Context): Boolean =
        prefs(context).getBoolean(KEY_TILTED_VIEW, true)

    fun setTiltedView(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_TILTED_VIEW, on).apply()
    }

    /** Auto-connect: keep retrying the dash link while a relevant screen is open. Default on. */
    fun autoConnect(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTOCONNECT, true)

    fun setAutoConnect(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTOCONNECT, on).apply()
    }

    /**
     * Wireless Android-Auto style background auto-connect: true whenever mode is not [AutoConnectMode.BATTERY_SAVER].
     */
    fun wirelessAutoConnect(context: Context): Boolean =
        autoConnectMode(context) != AutoConnectMode.BATTERY_SAVER

    fun setWirelessAutoConnect(context: Context, on: Boolean) {
        val current = autoConnectMode(context)
        val next = if (!on) AutoConnectMode.BATTERY_SAVER
        else if (current == AutoConnectMode.BATTERY_SAVER) AutoConnectMode.AUTOMATIC else current
        setAutoConnectMode(context, next)
    }

    fun autoConnectMode(context: Context): AutoConnectMode {
        val p = prefs(context)
        val stored = p.getString(KEY_AUTO_CONNECT_MODE, null)
        if (stored != null) return AutoConnectMode.fromId(stored)
        return if (p.getBoolean(KEY_WIRELESS_AA, true)) AutoConnectMode.AUTOMATIC else AutoConnectMode.BATTERY_SAVER
    }

    fun setAutoConnectMode(context: Context, mode: AutoConnectMode) {
        prefs(context).edit()
            .putString(KEY_AUTO_CONNECT_MODE, mode.id)
            .putBoolean(KEY_WIRELESS_AA, mode != AutoConnectMode.BATTERY_SAVER)
            .apply()
    }

    /** UI version: 2 = WayDash v2 (Modern Search-First Cockpit), 1 = Classic v1 UI. */
    fun uiVersion(context: Context): Int =
        prefs(context).getInt(KEY_UI_VERSION, 2)

    fun setUiVersion(context: Context, version: Int) {
        prefs(context).edit().putInt(KEY_UI_VERSION, version).apply()
    }

    /** Distance units: true = Kilometres, false = Miles. */
    fun unitsKm(context: Context): Boolean =
        prefs(context).getBoolean(KEY_UNITS_KM, true)

    fun setUnitsKm(context: Context, km: Boolean) {
        prefs(context).edit().putBoolean(KEY_UNITS_KM, km).apply()
    }

    /** SSID saved to Android's OS Saved Wi-Fi list via ACTION_WIFI_ADD_NETWORKS (empty if not yet saved). */
    fun wifiSavedSsid(context: Context): String =
        prefs(context).getString(KEY_WIFI_SAVED_SSID, "") ?: ""

    fun setWifiSavedSsid(context: Context, ssid: String) {
        prefs(context).edit().putString(KEY_WIFI_SAVED_SSID, ssid.trim()).apply()
    }

    /** Persisted monotonically increasing sequence for PendingIntent Wi-Fi demand registrations. */
    fun nextWifiPendingIntentSeq(context: Context): Int {
        val p = prefs(context)
        val next = p.getInt(KEY_WIFI_PI_SEQ, 0) + 1
        p.edit().putInt(KEY_WIFI_PI_SEQ, next).apply()
        return next
    }

    /** Currently active registered PendingIntent sequence (0 if none registered). */
    fun activeWifiPendingIntentSeq(context: Context): Int =
        prefs(context).getInt(KEY_ACTIVE_WIFI_PI_SEQ, 0)

    fun setActiveWifiPendingIntentSeq(context: Context, seq: Int) {
        prefs(context).edit().putInt(KEY_ACTIVE_WIFI_PI_SEQ, seq).apply()
    }

    /** Opaque revision counter bumped when SSID/password changes (avoids storing passwords in signatures). */
    fun suggestionRevision(context: Context): Int =
        prefs(context).getInt(KEY_SUGGESTION_REV, 1)

    fun bumpSuggestionRevision(context: Context): Int {
        val next = suggestionRevision(context) + 1
        prefs(context).edit().putInt(KEY_SUGGESTION_REV, next).apply()
        return next
    }

    /** Persisted background auth failure count + cooldown so reconnect loops never survive process death. */
    fun bgFailureCount(context: Context): Int = prefs(context).getInt(KEY_BG_FAILURE_COUNT, 0)
    fun bgCooldownUntilMs(context: Context): Long = prefs(context).getLong(KEY_BG_COOLDOWN_UNTIL_MS, 0L)
    fun manualDisconnectMs(context: Context): Long = prefs(context).getLong(KEY_MANUAL_DISCONNECT_MS, 0L)

    fun recordBgFailure(context: Context, count: Int, cooldownUntilMs: Long) {
        prefs(context).edit()
            .putInt(KEY_BG_FAILURE_COUNT, count)
            .putLong(KEY_BG_COOLDOWN_UNTIL_MS, cooldownUntilMs)
            .apply()
    }

    fun clearBgFailures(context: Context) {
        prefs(context).edit()
            .putInt(KEY_BG_FAILURE_COUNT, 0)
            .putLong(KEY_BG_COOLDOWN_UNTIL_MS, 0L)
            .apply()
    }

    fun setManualDisconnectMs(context: Context, timestampMs: Long) {
        prefs(context).edit().putLong(KEY_MANUAL_DISCONNECT_MS, timestampMs).apply()
    }
}
