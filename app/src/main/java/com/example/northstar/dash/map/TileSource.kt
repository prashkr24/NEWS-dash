package com.example.northstar.dash.map

import java.util.Locale
import kotlin.math.atan
import kotlin.math.sinh

/**
 * A pluggable raster-tile source for the dash map.
 *
 * The dash renderer consumes standard 256 px XYZ Web-Mercator tiles. Each source gets its
 * own disk-cache namespace so switching providers never mixes tile styles, and its own
 * attribution string which the renderer draws (a licensing requirement for Mappls).
 */
enum class TileSource(
    val id: String,
    val displayName: String,
    /** Compact label for the 4-way quick switcher on the Route screen. */
    val shortLabel: String,
    /** Short attribution the renderer draws bottom-right of the dash frame. */
    val attribution: String,
    /** Disk cache subdirectory + memory-cache key prefix. Bump suffix to invalidate. */
    val cacheNamespace: String,
    val requiresApiKey: Boolean,
    /** Highest zoom the provider serves; TileProvider synthesizes deeper zooms by upscaling. */
    val maxZoom: Int,
    /** True when base tiles use a dark night palette (adjusts fallback bg + contrast lift). */
    val isDarkTheme: Boolean = false,
    /** True when real-time TomTom traffic flow raster tiles can composite cleanly over base tiles. */
    val supportsTrafficOverlay: Boolean = false,
) {
    GOOGLE(
        id = "google",
        displayName = "Google Maps",
        shortLabel = "Google",
        attribution = "© Google",
        cacheNamespace = "tiles_gmaps_v1", // unchanged → existing cached tiles stay valid
        requiresApiKey = false,
        maxZoom = 20,
        isDarkTheme = false,
        supportsTrafficOverlay = false,
    ) {
        override fun url(z: Int, x: Int, y: Int, apiKey: String?, liveTraffic: Boolean): String {
            // Google's tile endpoint, keyless. Used for a PERSONAL, single-user,
            // non-distributed build (same caveat as upstream NorthStar). The compliant
            // path for any public release is Google's Map Tiles API.
            // With liveTraffic=true, lyrs=m,traffic bakes Google's real-time congestion
            // (green/amber/red/dark-red + road closures) directly into the tile.
            return if (liveTraffic) {
                val mirror = (x + y) and 3
                "https://mt$mirror.google.com/vt/lyrs=m,traffic&hl=en&z=$z&x=$x&y=$y"
            } else {
                "https://mt1.google.com/vt/lyrs=m&hl=en&z=$z&x=$x&y=$y"
            }
        }
    },

    TOMTOM_NIGHT(
        id = "tomtom_night",
        displayName = "TomTom Night",
        shortLabel = "TomTom",
        attribution = "© TomTom",
        cacheNamespace = "tiles_tomtom_night_v1",
        requiresApiKey = true,
        maxZoom = 20,
        isDarkTheme = true,
        supportsTrafficOverlay = true,
    ) {
        override fun url(z: Int, x: Int, y: Int, apiKey: String?, liveTraffic: Boolean): String {
            val sub = "abcd"[(x + y) and 3]
            return "https://$sub.api.tomtom.com/map/1/tile/basic/night/$z/$x/$y.png?key=${apiKey ?: ""}&tileSize=256&view=IN"
        }
    },

    OLA_MAPS(
        id = "ola_maps",
        displayName = "Ola Maps",
        shortLabel = "Ola",
        attribution = "© Ola Maps © OSM",
        cacheNamespace = "tiles_ola_dark_v1",
        requiresApiKey = true,
        maxZoom = 20,
        isDarkTheme = true,
        supportsTrafficOverlay = true,
    ) {
        override fun url(z: Int, x: Int, y: Int, apiKey: String?, liveTraffic: Boolean): String {
            // Ola Maps Static API (powered by MapLibre/TileServer-GL where zoom 0 = 512 px world,
            // so a 256 px Web-Mercator tile at XYZ zoom z corresponds to MapLibre zoom z - 1).
            val n = 1 shl z
            val lng = (x + 0.5) / n * 360.0 - 180.0
            val lat = Math.toDegrees(atan(sinh(Math.PI * (1.0 - 2.0 * (y + 0.5) / n))))
            val mlZoom = (z - 1).coerceAtLeast(0)
            return String.format(
                Locale.US,
                "https://api.olamaps.io/tiles/v1/styles/default-dark-standard/static/%.6f,%.6f,%d/256x256.png?api_key=%s",
                lng, lat, mlZoom, apiKey ?: "",
            )
        }

        override fun blockUrl(z: Int, bx: Int, by: Int, apiKey: String?): String {
            // 2×2 block (512×512 px) centred on the grid intersection (bx+1, by+1) at MapLibre zoom z - 1:
            // quarters API call count and renders street labels seamlessly across internal quadrant seams.
            val n = 1 shl z
            val lng = (bx + 1.0) / n * 360.0 - 180.0
            val lat = Math.toDegrees(atan(sinh(Math.PI * (1.0 - 2.0 * (by + 1.0) / n))))
            val mlZoom = (z - 1).coerceAtLeast(0)
            return String.format(
                Locale.US,
                "https://api.olamaps.io/tiles/v1/styles/default-dark-standard/static/%.6f,%.6f,%d/512x512.png?api_key=%s",
                lng, lat, mlZoom, apiKey ?: "",
            )
        }
    },

    MAPPLS(
        id = "mappls",
        displayName = "Mappls · Beta",
        shortLabel = "Mappls",
        attribution = "© Mappls | MapmyIndia",
        cacheNamespace = "tiles_mappls_v2", // v2: still_image-based tiles
        requiresApiKey = true,
        maxZoom = 18, // Still Image API zoom range is 4–18 per Mappls docs
    ) {
        override fun url(z: Int, x: Int, y: Int, apiKey: String?, liveTraffic: Boolean): String {
            // Mappls' DOCUMENTED Still Image API, used as a tile server: a 256×256 image
            // at zoom z centred on the tile's centre IS that XYZ tile in Web Mercator.
            // Docs: github.com/MapmyIndia/mapmyindia-rest-api (still-map-image-api).
            val n = 1 shl z
            val lng = (x + 0.5) / n * 360.0 - 180.0
            val lat = Math.toDegrees(atan(sinh(Math.PI * (1.0 - 2.0 * (y + 0.5) / n))))
            return String.format(
                Locale.US,
                "https://apis.mapmyindia.com/advancedmaps/v1/%s/still_image?center=%.6f,%.6f&zoom=%d&size=256x256&ssf=0",
                apiKey ?: "", lat, lng, z,
            )
        }

        override fun blockUrl(z: Int, bx: Int, by: Int, apiKey: String?): String {
            // Centre = the grid POINT (bx+1, by+1) where the 2×2 block's four tiles meet.
            val n = 1 shl z
            val lng = (bx + 1.0) / n * 360.0 - 180.0
            val lat = Math.toDegrees(atan(sinh(Math.PI * (1.0 - 2.0 * (by + 1.0) / n))))
            return String.format(
                Locale.US,
                "https://apis.mapmyindia.com/advancedmaps/v1/%s/still_image?center=%.6f,%.6f&zoom=%d&size=512x512&ssf=0",
                apiKey ?: "", lat, lng, z,
            )
        }
    },

    MAPLIBRE_3D(
        id = "maplibre3d",
        displayName = "MapLibre 3D · Beta",
        shortLabel = "3D",
        attribution = "© OpenMapTiles © OpenStreetMap",
        cacheNamespace = "tiles_gmaps_v1", // unused: this source is rendered by Building3DRenderer,
        requiresApiKey = false,             // not the raster TileProvider. Namespace kept valid as a safety net.
        maxZoom = 20,
        isDarkTheme = true,
    ) {
        // Rendered via MapLibre vector snapshot (Building3DRenderer), NOT raster tiles.
        // If the 3D path ever yields no snapshot, redrawFrame falls back to flat tiles,
        // and these keyless Google URLs are what that fallback fetches.
        override fun url(z: Int, x: Int, y: Int, apiKey: String?, liveTraffic: Boolean): String =
            "https://mt1.google.com/vt/lyrs=m&hl=en&z=$z&x=$x&y=$y"
    };

    /** Build the fetch URL for one tile. [apiKey] is ignored by keyless sources. */
    abstract fun url(z: Int, x: Int, y: Int, apiKey: String? = null, liveTraffic: Boolean = false): String

    /**
     * Optional batched fetch: URL for ONE image covering the 2×2 tile block anchored at even
     * coords ([bx],[by]) — a 512×512 still image centred on the corner where the four tiles
     * meet. Returns null for sources that serve true XYZ tiles (no batching needed).
     */
    open fun blockUrl(z: Int, bx: Int, by: Int, apiKey: String? = null): String? = null

    companion object {
        const val GOOGLE_TRAFFIC_NAMESPACE = "tiles_gmaps_traffic_v1"
        const val TOMTOM_TRAFFIC_NAMESPACE = "tiles_tomtom_traffic_v1"

        fun fromId(id: String?): TileSource =
            entries.firstOrNull { it.id == id } ?: GOOGLE

        /** Transparent 256×256 real-time traffic flow raster tile from TomTom Traffic API v4. */
        fun tomtomTrafficFlowUrl(z: Int, x: Int, y: Int, tomtomKey: String): String {
            val sub = "abcd"[(x + y) and 3]
            return "https://$sub.api.tomtom.com/traffic/map/4/tile/flow/relative0-dark/$z/$x/$y.png?key=$tomtomKey&tileSize=256"
        }
    }
}
