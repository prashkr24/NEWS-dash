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
     * Wireless Android-Auto style background auto-connect: automatically detects the bike's
     * RE_* Wi-Fi hotspot in the background and starts streaming without needing to open the app.
     */
    fun wirelessAutoConnect(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WIRELESS_AA, true)

    fun setWirelessAutoConnect(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_WIRELESS_AA, on).apply()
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

    private const val KEY_WELCOME_NAME = "welcome_rider_name"
    private const val KEY_WELCOME_ANIM = "welcome_anim_enabled"
    private const val KEY_HANDSHAKE_NAME = "handshake_device_name"
    const val DEFAULT_WELCOME_NAME = "Prashant"
    const val DEFAULT_HANDSHAKE_NAME = "WayDash"

    /** SSID saved to Android's OS Saved Wi-Fi list via ACTION_WIFI_ADD_NETWORKS (empty if not yet saved). */
    fun wifiSavedSsid(context: Context): String =
        prefs(context).getString(KEY_WIFI_SAVED_SSID, "") ?: ""

    fun setWifiSavedSsid(context: Context, ssid: String) {
        prefs(context).edit().putString(KEY_WIFI_SAVED_SSID, ssid.trim()).apply()
    }

    /** Custom rider name or greeting shown on the Tripper Dash welcome animation when connected. */
    fun welcomeName(context: Context): String =
        (prefs(context).getString(KEY_WELCOME_NAME, DEFAULT_WELCOME_NAME) ?: DEFAULT_WELCOME_NAME)
            .trim()
            .ifBlank { DEFAULT_WELCOME_NAME }

    fun setWelcomeName(context: Context, name: String) {
        prefs(context).edit().putString(KEY_WELCOME_NAME, name.trim()).apply()
    }

    /** Whether to play the animated welcome card on the Tripper Dash when a session begins. */
    fun welcomeAnimEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WELCOME_ANIM, true)

    fun setWelcomeAnimEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_WELCOME_ANIM, on).apply()
    }

    /**
     * Device/rider label sent in K1G `hostnameAnnounce` (`06 0B`), which the cluster firmware
     * displays on its ~1s black handshake screen (`"You're connected to <X>"`).
     */
    fun handshakeName(context: Context): String =
        (prefs(context).getString(KEY_HANDSHAKE_NAME, DEFAULT_HANDSHAKE_NAME) ?: DEFAULT_HANDSHAKE_NAME)
            .trim()
            .ifBlank { DEFAULT_HANDSHAKE_NAME }

    fun setHandshakeName(context: Context, name: String) {
        prefs(context).edit().putString(KEY_HANDSHAKE_NAME, name.trim()).apply()
    }

    /** Formats e.g. `"Prashant"` → `"Welcome Prashant"` without double-prefixing `"Welcome ..."`. */
    fun formatWelcomeTitle(raw: String): String {
        val clean = raw.trim().ifBlank { DEFAULT_WELCOME_NAME }
        val lower = clean.lowercase()
        val hasGreetingPrefix = lower.startsWith("welcome") ||
            lower.startsWith("hey ") ||
            lower.startsWith("hi ") ||
            lower.startsWith("hello") ||
            lower.startsWith("namaste") ||
            lower.startsWith("good ")
        return if (hasGreetingPrefix) clean else "Welcome $clean"
    }
}
