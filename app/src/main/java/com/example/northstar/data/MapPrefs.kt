package com.example.northstar.data

import android.content.Context
import com.example.northstar.dash.map.TileSource

/**
 * Rider's map-provider choice for the dash renderer, plus the Mappls REST key.
 * Same SharedPreferences pattern as [AuthPrefs].
 */
enum class MapThemeMode(val id: String, val label: String) {
    LIGHT("light", "Light"),
    DARK("dark", "Dark"),
    AUTO("auto", "Auto");

    companion object {
        fun fromId(id: String?): MapThemeMode =
            entries.firstOrNull { it.id == id } ?: AUTO
    }
}

object MapPrefs {
    private const val PREFS = "map_prefs"
    private const val KEY_TILE_SOURCE = "tile_source"
    private const val KEY_MAPPLS_KEY = "mappls_rest_key"
    private const val KEY_OLA_KEY = "ola_maps_api_key"
    private const val KEY_LIVE_TRAFFIC = "live_traffic_enabled"
    private const val KEY_THEME_MODE = "map_theme_mode"

    // Rider's own Mappls REST key, baked in as the default so the phone needs no typing.
    // Still overridable from Settings → Dash map → Mappls → "Change REST key".
    private const val DEFAULT_MAPPLS_KEY = "b21986d499090bb09cec83078eb22f29"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun tileSource(context: Context): TileSource =
        TileSource.fromId(prefs(context).getString(KEY_TILE_SOURCE, null))
            .let { if (it == TileSource.MAPPLS) TileSource.GOOGLE else it }  // Mappls retired from UI

    fun setTileSource(context: Context, source: TileSource) {
        prefs(context).edit().putString(KEY_TILE_SOURCE, source.id).apply()
    }

    /** Light / Dark / Auto day-night theme for the Dash map (default AUTO: Light 06:00–18:29, Dark 18:30–05:59). */
    fun themeMode(context: Context): MapThemeMode =
        MapThemeMode.fromId(prefs(context).getString(KEY_THEME_MODE, null))

    fun setThemeMode(context: Context, mode: MapThemeMode) {
        prefs(context).edit().putString(KEY_THEME_MODE, mode.id).apply()
    }

    /** Resolves whether the Dash map should currently render in Dark mode. */
    fun isDarkActive(
        context: Context,
        cal: java.util.Calendar = java.util.Calendar.getInstance(),
    ): Boolean = when (themeMode(context)) {
        MapThemeMode.LIGHT -> false
        MapThemeMode.DARK  -> true
        MapThemeMode.AUTO  -> isNightHour(
            cal.get(java.util.Calendar.HOUR_OF_DAY),
            cal.get(java.util.Calendar.MINUTE),
        )
    }

    /** Pure helper: night riding window is 18:30 through 05:59 local time. */
    fun isNightHour(hourOfDay: Int, minute: Int = 0): Boolean {
        val totalMin = hourOfDay * 60 + minute
        return totalMin < 6 * 60 || totalMin >= 18 * 60 + 30
    }

    /** Whether real-time traffic congestion is rendered on the Dash map (default true). */
    fun liveTraffic(context: Context): Boolean =
        prefs(context).getBoolean(KEY_LIVE_TRAFFIC, true)

    fun setLiveTraffic(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_LIVE_TRAFFIC, on).apply()
    }

    /** Raw handle for change listeners (TileProvider self-wires through this). */
    fun raw(context: Context) = prefs(context)

    fun mapplsKey(context: Context): String? =
        prefs(context).getString(KEY_MAPPLS_KEY, null)?.takeIf { it.isNotBlank() }
            ?: DEFAULT_MAPPLS_KEY.takeIf { it.isNotBlank() }

    fun setMapplsKey(context: Context, key: String) {
        prefs(context).edit().putString(KEY_MAPPLS_KEY, key.trim()).apply()
    }

    fun olaKey(context: Context): String? =
        prefs(context).getString(KEY_OLA_KEY, null)?.trim()?.takeIf { it.isNotBlank() }

    fun setOlaKey(context: Context, key: String) {
        prefs(context).edit().putString(KEY_OLA_KEY, key.trim()).apply()
    }

    /** Resolves the API key required by [source], or null for keyless providers. */
    fun apiKeyFor(context: Context, source: TileSource): String? = when (source) {
        TileSource.TOMTOM_NIGHT -> RoutePrefs.tomtomKey(context)
        TileSource.OLA_MAPS     -> olaKey(context)
        TileSource.MAPPLS       -> mapplsKey(context)
        TileSource.GOOGLE,
        TileSource.MAPLIBRE_3D  -> null
    }

    /**
     * The source that should actually be used for rendering: falls back to Google if a keyed
     * provider (e.g. Ola Maps) is selected before an API key has been entered, so the dash never goes blank.
     */
    fun effectiveTileSource(context: Context): TileSource {
        val chosen = tileSource(context)
        return if (chosen.requiresApiKey && apiKeyFor(context, chosen) == null) TileSource.GOOGLE else chosen
    }
}
