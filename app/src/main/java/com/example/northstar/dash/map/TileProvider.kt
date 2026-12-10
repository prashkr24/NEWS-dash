package com.example.northstar.dash.map

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import android.util.LruCache
import com.example.northstar.data.MapPrefs
import com.example.northstar.dash.nav.GeoPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Raster tile provider with memory + disk cache — now source-pluggable (Google / Mappls).
 *
 * Differences from upstream NorthStar:
 *  • Tile URLs come from [TileSource] instead of a hardcoded template.
 *  • Disk cache lives under a per-source namespace, and memory-cache keys are prefixed with
 *    the namespace, so switching providers mid-session never mixes tile styles.
 *  • [setSource] switches provider at runtime; the next rendered frame uses the new tiles.
 *
 * Everything else (byte-budgeted LruCache, decode-before-cache, rate-limited fetches through
 * the internet-capable network while bound to the Tripper's Wi-Fi, prefetch strategies) is
 * kept identical to upstream.
 */
class TileProvider(
    private val context: Context,
    private val scope: CoroutineScope,
    initialSource: TileSource = MapPrefs.effectiveTileSource(context),
) {
    companion object {
        private const val TAG = "TileProvider"
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
        private const val MAX_PREFETCH_TILES = 600
        private const val MAX_PREFETCH_KEYED_TILES = 120
        private const val MIN_FETCH_GAP_MS = 60L
        /** Live traffic tiles re-validate in the background every 2 minutes without blanking the frame. */
        private const val TRAFFIC_TTL_MS = 120_000L

        /** ~1/5 of the app heap for the tile cache, clamped to a sane 48–128 MB. */
        private fun memoryCacheBytes(ctx: Context): Int {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val heapBytes = am.memoryClass.toLong() * 1024L * 1024L
            return (heapBytes / 5L).coerceIn(48L * 1024 * 1024, 128L * 1024 * 1024).toInt()
        }
    }

    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Volatile var source: TileSource = initialSource
        private set
    @Volatile var liveTrafficEnabled: Boolean = MapPrefs.liveTraffic(context)
        private set
    @Volatile var darkModeActive: Boolean = MapPrefs.isDarkActive(context)
        private set
    @Volatile private var lastAutoThemeCheckMs = System.currentTimeMillis()
    @Volatile private var apiKey: String? = MapPrefs.apiKeyFor(context, initialSource)
    @Volatile private var tomtomTrafficKey: String? = com.example.northstar.data.RoutePrefs.tomtomKey(context)
    @Volatile private var diskDir: File = dirFor(initialSource, liveTrafficEnabled, darkModeActive)
    private val versionCounter = java.util.concurrent.atomic.AtomicLong(1L)
    val tileVersion: Long get() = versionCounter.get()

    private fun baseNamespace(s: TileSource, traffic: Boolean, dark: Boolean): String =
        s.cacheNamespaceFor(traffic, dark)

    private fun dirFor(s: TileSource, traffic: Boolean, dark: Boolean) =
        File(context.cacheDir, baseNamespace(s, traffic, dark)).apply { mkdirs() }

    private fun trafficDir(dark: Boolean) =
        File(context.cacheDir, TileSource.trafficNamespaceFor(dark)).apply { mkdirs() }

    private fun baseTtlMs(s: TileSource, traffic: Boolean): Long =
        if (s == TileSource.GOOGLE && traffic) TRAFFIC_TTL_MS else 0L

    private val memory = object : LruCache<String, Bitmap>(memoryCacheBytes(context)) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }
    private val fetchedAtMs = ConcurrentHashMap<String, Long>()
    private val inflight = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var lastFetchAt = 0L

    // Self-wiring: react to Settings changes (provider, theme mode, live-traffic toggle, Ola/TomTom/Mappls keys)
    // with no ViewModel plumbing. Held as fields — SharedPreferences keeps listeners weakly.
    private val prefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        syncFromPrefs()
    }
    init {
        MapPrefs.raw(context).registerOnSharedPreferenceChangeListener(prefListener)
        com.example.northstar.data.RoutePrefs.raw(context).registerOnSharedPreferenceChangeListener(prefListener)
    }

    private fun syncFromPrefs() {
        liveTrafficEnabled = MapPrefs.liveTraffic(context)
        darkModeActive = MapPrefs.isDarkActive(context)
        lastAutoThemeCheckMs = System.currentTimeMillis()
        tomtomTrafficKey = com.example.northstar.data.RoutePrefs.tomtomKey(context)
        val eff = MapPrefs.effectiveTileSource(context)
        apiKey = MapPrefs.apiKeyFor(context, eff)
        source = eff
        diskDir = dirFor(eff, liveTrafficEnabled, darkModeActive)
        versionCounter.incrementAndGet()
    }

    /** True when the Dash map should render in Dark mode (Light / Dark / Auto 18:30–05:59). */
    fun isDarkThemeActive(): Boolean = darkModeActive

    /** Re-evaluates Auto day/night boundaries every 30s so dusk/dawn transitions happen live mid-ride. */
    fun refreshAutoThemeIfNeeded(nowMs: Long = System.currentTimeMillis()) {
        if (nowMs - lastAutoThemeCheckMs < 30_000L) return
        lastAutoThemeCheckMs = nowMs
        val nextDark = MapPrefs.isDarkActive(context)
        if (nextDark != darkModeActive) {
            darkModeActive = nextDark
            diskDir = dirFor(source, liveTrafficEnabled, nextDark)
            versionCounter.incrementAndGet()
            Log.i(TAG, "Auto map theme transitioned to ${if (nextDark) "DARK" else "LIGHT"}")
        }
    }

    /**
     * Switch tile provider at runtime (e.g. from Settings). Memory-cache keys are namespaced,
     * so old-source bitmaps simply age out of the LRU; the disk caches are fully separate.
     */
    fun setSource(newSource: TileSource) {
        liveTrafficEnabled = MapPrefs.liveTraffic(context)
        darkModeActive = MapPrefs.isDarkActive(context)
        lastAutoThemeCheckMs = System.currentTimeMillis()
        tomtomTrafficKey = com.example.northstar.data.RoutePrefs.tomtomKey(context)
        apiKey = MapPrefs.apiKeyFor(context, newSource)
        val nextDir = dirFor(newSource, liveTrafficEnabled, darkModeActive)
        val changed = newSource != source || nextDir.absolutePath != diskDir.absolutePath
        source = newSource
        diskDir = nextDir
        versionCounter.incrementAndGet()
        if (changed) {
            Log.i(TAG, "Tile source switched to ${newSource.displayName} (traffic=$liveTrafficEnabled, dark=$darkModeActive)")
        }
    }

    /** True when MapRenderer should composite TomTom's transparent live-traffic flow layer over base tiles. */
    fun shouldDrawTrafficOverlay(): Boolean =
        liveTrafficEnabled && source.supportsTrafficOverlay && !tomtomTrafficKey.isNullOrBlank()

    /** Attribution string reflecting the active base map, route traffic engine, and flow overlay. */
    fun activeAttribution(routeTrafficEngine: String = ""): String = when {
        shouldDrawTrafficOverlay() && source == TileSource.OLA_MAPS && routeTrafficEngine == "Ola" ->
            "${source.attribution} · Traffic © Ola & TomTom"
        shouldDrawTrafficOverlay() && source != TileSource.TOMTOM_NIGHT ->
            "${source.attribution} · Traffic © TomTom"
        liveTrafficEnabled && routeTrafficEngine == "Ola" && source != TileSource.OLA_MAPS ->
            "${source.attribution} · Route Traffic © Ola"
        else ->
            source.attribution
    }

    /** Memory-cache key, namespaced by source + theme (+ Google traffic mode) so styles never mix. */
    private fun memKey(key: String, dark: Boolean = darkModeActive) =
        "${baseNamespace(source, liveTrafficEnabled, dark)}|$key"

    private fun trafficMemKey(key: String, dark: Boolean = darkModeActive) =
        "${TileSource.trafficNamespaceFor(dark)}|$key"

    /** Non-blocking: returns the cached tile (revalidating stale traffic in background), else kicks off async load. */
    fun get(z: Int, x: Int, y: Int): Bitmap? {
        val max = 1 shl z
        if (y < 0 || y >= max) return null
        val xw = ((x % max) + max) % max
        val key = "$z/$xw/$y"
        val dark = darkModeActive
        val mk = memKey(key, dark)
        val ttl = baseTtlMs(source, liveTrafficEnabled)
        val now = System.currentTimeMillis()

        memory.get(mk)?.let { cached ->
            if (ttl > 0L && now - (fetchedAtMs[mk] ?: 0L) > ttl && z <= source.maxZoom) {
                // Stale-while-revalidate: keep returning cached tile seamlessly while refreshing async.
                if (inflight.add(mk)) {
                    scope.launch(Dispatchers.IO) {
                        try {
                            fetchKey(z, xw, y, key, dark)?.let { fresh ->
                                fetchedAtMs[mk] = System.currentTimeMillis()
                                memory.put(mk, fresh)
                                versionCounter.incrementAndGet()
                            }
                        } finally {
                            inflight.remove(mk)
                        }
                    }
                }
            }
            return cached
        }

        val targetDir = dirFor(source, liveTrafficEnabled, dark)
        if (inflight.add(mk)) {
            scope.launch(Dispatchers.IO) {
                try {
                    val raw = if (z > source.maxZoom) {
                        synthesizeFromAncestor(z, xw, y, dark)
                    } else {
                        val diskPair = loadDiskWithAge(targetDir, key)
                        val diskFresh = diskPair != null && (ttl <= 0L || now - diskPair.second <= ttl)
                        if (diskFresh) {
                            fetchedAtMs[mk] = diskPair!!.second
                            diskPair.first
                        } else {
                            fetchKey(z, xw, y, key, dark)?.also { fetchedAtMs[mk] = System.currentTimeMillis() }
                                ?: diskPair?.first?.also { fetchedAtMs[mk] = diskPair.second }
                        }
                    }
                    if (raw != null) {
                        memory.put(mk, raw)
                        versionCounter.incrementAndGet()
                    }
                } finally {
                    inflight.remove(mk)
                }
            }
        }
        return null
    }

    /**
     * Non-blocking fetch for TomTom's transparent 256×256 real-time traffic flow overlay tile
     * (`relative0` in Light mode, `relative0-dark` in Dark mode), used on TomTom & Ola Maps.
     */
    fun getTrafficOverlay(z: Int, x: Int, y: Int): Bitmap? {
        if (!shouldDrawTrafficOverlay()) return null
        val max = 1 shl z
        if (y < 0 || y >= max) return null
        val xw = ((x % max) + max) % max
        val key = "$z/$xw/$y"
        val dark = darkModeActive
        val mk = trafficMemKey(key, dark)
        val tDir = trafficDir(dark)
        val now = System.currentTimeMillis()

        memory.get(mk)?.let { cached ->
            if (now - (fetchedAtMs[mk] ?: 0L) > TRAFFIC_TTL_MS) {
                if (inflight.add(mk)) {
                    scope.launch(Dispatchers.IO) {
                        try {
                            fetchTrafficOverlayTile(z, xw, y, key, dark, tDir)?.let { fresh ->
                                fetchedAtMs[mk] = System.currentTimeMillis()
                                memory.put(mk, fresh)
                                versionCounter.incrementAndGet()
                            }
                        } finally {
                            inflight.remove(mk)
                        }
                    }
                }
            }
            return cached
        }

        if (inflight.add(mk)) {
            scope.launch(Dispatchers.IO) {
                try {
                    val diskPair = loadDiskWithAge(tDir, key)
                    val diskFresh = diskPair != null && (now - diskPair.second <= TRAFFIC_TTL_MS)
                    val bmp = if (diskFresh) {
                        fetchedAtMs[mk] = diskPair!!.second
                        diskPair.first
                    } else {
                        fetchTrafficOverlayTile(z, xw, y, key, dark, tDir)?.also { fetchedAtMs[mk] = System.currentTimeMillis() }
                    }
                    if (bmp != null) {
                        memory.put(mk, bmp)
                        versionCounter.incrementAndGet()
                    }
                } finally {
                    inflight.remove(mk)
                }
            }
        }
        return null
    }

    /** Memory-cache-only peek for the transparent live-traffic overlay (render-thread safe). */
    fun getCachedTrafficOverlay(z: Int, x: Int, y: Int): Bitmap? {
        if (!shouldDrawTrafficOverlay()) return null
        val max = 1 shl z
        if (y < 0 || y >= max) return null
        val xw = ((x % max) + max) % max
        return memory.get(trafficMemKey("$z/$xw/$y"))
    }

    /**
     * For zooms above the provider's ceiling (e.g. Mappls stops at 18 while nav rides at
     * 19–20): fetch the deepest real ancestor tile and upscale the matching sub-region to a
     * full 256 px tile. Memory-cached only — it's derived data, cheap to recreate.
     */
    private fun synthesizeFromAncestor(z: Int, x: Int, y: Int, dark: Boolean = darkModeActive): Bitmap? {
        val za = source.maxZoom
        val d = z - za
        if (d <= 0 || d > 3) return null // >8× upscale is mush; renderer's fallback can cope
        val xa = x shr d; val ya = y shr d
        val ancKey = "$za/$xa/$ya"
        val targetDir = dirFor(source, liveTrafficEnabled, dark)
        val mk = memKey(ancKey, dark)
        val anc = memory.get(mk)
            ?: (loadDiskWithAge(targetDir, ancKey)?.first ?: fetchKey(za, xa, ya, ancKey, dark))?.also { memory.put(mk, it) }
            ?: return null
        val cells = 1 shl d
        val sub = anc.width / cells
        if (sub <= 0) return null
        val sx = (x and (cells - 1)) * sub
        val sy = (y and (cells - 1)) * sub
        return try {
            val crop = Bitmap.createBitmap(anc, sx, sy, sub, sub)
            val scaled = Bitmap.createScaledBitmap(crop, 256, 256, true)
            if (crop !== scaled && crop !== anc) crop.recycle()
            scaled
        } catch (e: Exception) {
            Log.w(TAG, "Synth $z/$x/$y failed: ${e.message}"); null
        }
    }

    /**
     * Memory-cache-only peek — render-thread safe and never triggers a load. Used by the
     * renderer to substitute a cached neighbouring-zoom tile while the exact one loads.
     */
    fun getCached(z: Int, x: Int, y: Int): Bitmap? {
        val max = 1 shl z
        if (y < 0 || y >= max) return null
        val xw = ((x % max) + max) % max
        return memory.get(memKey("$z/$xw/$y"))
    }

    /** Warm a single zoom level around a point right now (e.g. right after the rider zooms). */
    fun prefetchZoom(lat: Double, lng: Double, z: Int, radius: Int = 2) {
        if (z < 0) return
        val zc = minOf(z, source.maxZoom)
        scope.launch(Dispatchers.IO) { prefetchAround(lat, lng, zc, radius) }
    }

    /** Prefetch tiles around a point (and optionally a straight corridor) into disk. */
    fun prefetch(lat: Double, lng: Double, fromLat: Double? = null, fromLng: Double? = null) {
        // Ephemeral 2-minute Google traffic tiles only need the active riding zoom warmed.
        if (source == TileSource.GOOGLE && liveTrafficEnabled) {
            prefetchZoom(lat, lng, com.example.northstar.data.DashPrefs.zoom(context), radius = 1)
            return
        }
        val cap = if (source.requiresApiKey) MAX_PREFETCH_KEYED_TILES else MAX_PREFETCH_TILES
        scope.launch(Dispatchers.IO) {
            var count = 0
            for (z in 11..minOf(20, source.maxZoom)) {
                val radius = if (z in 15..16) 2 else 1
                count += prefetchAround(lat, lng, z, radius)
                if (fromLat != null && fromLng != null) {
                    count += prefetchAround(fromLat, fromLng, z, radius)
                    if (z in 12..13) for (i in 1..8) {
                        val f = i / 9.0
                        count += prefetchAround(fromLat + (lat - fromLat) * f, fromLng + (lng - fromLng) * f, z, 1)
                    }
                }
                if (count > cap) break
            }
            Log.i(TAG, "Prefetch (point) done — ~$count tiles ensured [${source.id}]")
        }
    }

    /** Prefetch tiles along the actual route polyline so offline riding has coverage. */
    fun prefetchRoute(route: List<GeoPoint>) {
        if (route.size < 2) return
        if (source == TileSource.GOOGLE && liveTrafficEnabled) return
        val cap = if (source.requiresApiKey) MAX_PREFETCH_KEYED_TILES else MAX_PREFETCH_TILES
        scope.launch(Dispatchers.IO) {
            var count = 0
            for (z in 12..minOf(16, source.maxZoom)) {
                val seen = HashSet<String>()
                val step = if (z >= 15) 1 else 3
                var i = 0
                while (i < route.size) {
                    val p = route[i]
                    val cx = Mercator.lngToTileX(p.lng, z).toInt()
                    val cy = Mercator.latToTileY(p.lat, z).toInt()
                    val r = if (z >= 15) 1 else 0
                    for (dx in -r..r) for (dy in -r..r) {
                        val key = "$z/${cx + dx}/${cy + dy}"
                        if (seen.add(key) && !diskFile(key).exists()) {
                            fetchKey(z, cx + dx, cy + dy, key); count++
                        }
                    }
                    i += step
                    if (count > cap) break
                }
                if (count > cap) break
            }
            Log.i(TAG, "Prefetch (route) done — ~$count tiles ensured [${source.id}]")
        }
    }

    private fun prefetchAround(lat: Double, lng: Double, z: Int, radius: Int): Int {
        val cx = Mercator.lngToTileX(lng, z).toInt()
        val cy = Mercator.latToTileY(lat, z).toInt()
        var n = 0
        for (dx in -radius..radius) for (dy in -radius..radius) {
            val x = cx + dx; val y = cy + dy
            if (y < 0 || y >= (1 shl z)) continue
            val key = "$z/$x/$y"
            if (!diskFile(key).exists()) { fetchKey(z, x, y, key); n++ }
        }
        return n
    }

    // ── Internals ─────────────────────────────────────────────────────────

    // Batched (block) fetching: up to 3 concurrent Ola/Mappls requests — each 512×512
    // request covers 4 tiles, so total request count is quartered.
    private val blockPermits = java.util.concurrent.Semaphore(3)
    private val blocksInflight = ConcurrentHashMap<String, java.util.concurrent.CountDownLatch>()

    private fun applyProviderHeaders(conn: HttpURLConnection, url: URL) {
        conn.setRequestProperty("User-Agent", USER_AGENT)
        if (url.host.contains("olamaps.io", ignoreCase = true)) {
            conn.setRequestProperty("X-Request-Id", java.util.UUID.randomUUID().toString())
        }
    }

    /**
     * Fetch the 2×2 block containing (z,x,y) as one 512×512 image, slice into four 256 px
     * tiles, cache all four (disk + memory), and return the requested one. Concurrent
     * requests for tiles of the same block wait on one fetch instead of duplicating it.
     * Returns null on any failure so the caller falls back to a single-tile fetch.
     */
    private fun fetchBlock(z: Int, x: Int, y: Int, dark: Boolean = darkModeActive): Bitmap? {
        val src = source
        val traffic = liveTrafficEnabled
        val ns = baseNamespace(src, traffic, dark)
        val dir = dirFor(src, traffic, dark)
        val keyForSrc = if (src.requiresApiKey) apiKey else null
        if (src.requiresApiKey && keyForSrc == null) return null

        val bx = x - (x % 2); val by = y - (y % 2)
        val blockKey = "$ns|B$z/$bx/$by"
        val wantKey = "$z/$x/$y"

        // Dedup: one fetch per block; late arrivals wait, then read the cache.
        val myLatch = java.util.concurrent.CountDownLatch(1)
        val existing = blocksInflight.putIfAbsent(blockKey, myLatch)
        if (existing != null) {
            try { existing.await(12, java.util.concurrent.TimeUnit.SECONDS) } catch (_: InterruptedException) {}
            return memory.get("$ns|$wantKey") ?: loadDiskWithAge(dir, wantKey)?.first
        }

        try {
            blockPermits.acquire()
            try {
                val urlStr = src.blockUrl(z, bx, by, keyForSrc, dark) ?: return null
                val net = internetNetwork()
                val url = URL(urlStr)
                val conn = (net?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
                applyProviderHeaders(conn, url)
                conn.connectTimeout = 8_000
                conn.readTimeout = 10_000
                if (conn.responseCode !in 200..299) {
                    Log.w(TAG, "Block $blockKey HTTP ${conn.responseCode}"); conn.disconnect(); return null
                }
                val bytes = conn.inputStream.use { it.readBytes() }
                conn.disconnect()
                val img = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
                if (img.width != 512 || img.height != 512) {
                    // API ignored/clamped size=512 → batching unsupported; caller falls back.
                    Log.w(TAG, "Block image is ${img.width}×${img.height}, expected 512 — disabling batch for this fetch")
                    return null
                }
                val stampedNow = System.currentTimeMillis()
                var wanted: Bitmap? = null
                for (dy in 0..1) for (dx in 0..1) {
                    val tx = bx + dx; val ty = by + dy
                    if (ty < 0 || ty >= (1 shl z)) continue
                    val tile = Bitmap.createBitmap(img, dx * 256, dy * 256, 256, 256)
                    val tKey = "$z/$tx/$ty"
                    val tMem = "$ns|$tKey"
                    fetchedAtMs[tMem] = stampedNow
                    memory.put(tMem, tile)
                    try {
                        val out = java.io.ByteArrayOutputStream()
                        tile.compress(Bitmap.CompressFormat.PNG, 100, out)
                        File(dir, tKey.replace('/', '_') + ".png").writeBytes(out.toByteArray())
                    } catch (e: Exception) {
                        Log.w(TAG, "Block tile $tKey disk write failed: ${e.message}")
                    }
                    if (tx == x && ty == y) wanted = tile
                }
                versionCounter.incrementAndGet()
                return wanted
            } finally {
                blockPermits.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Block $blockKey fetch failed: ${e.message}")
            return null
        } finally {
            blocksInflight.remove(blockKey)
            myLatch.countDown()
        }
    }

    private fun diskFile(key: String) = File(diskDir, key.replace('/', '_') + ".png")

    private fun loadDiskWithAge(dir: File, key: String): Pair<Bitmap, Long>? {
        val f = File(dir, key.replace('/', '_') + ".png")
        if (!f.exists()) return null
        val bmp = BitmapFactory.decodeFile(f.absolutePath) ?: return null
        return bmp to f.lastModified()
    }

    private fun fetchKey(z: Int, x: Int, y: Int, key: String, dark: Boolean = darkModeActive): Bitmap? {
        val max = 1 shl z
        if (y < 0 || y >= max) return null

        // Snapshot source + traffic + theme + key + dir together so a mid-fetch switch can't write
        // a tile from provider/theme A into provider/theme B's cache directory.
        val src = source
        val traffic = liveTrafficEnabled
        val dir = dirFor(src, traffic, dark)
        val keyForSrc = if (src.requiresApiKey) apiKey else null

        // ── Batched path (Ola Maps / Mappls): one 512×512 image = the whole 2×2 block ──
        if (src.blockUrl(z, 0, 0, "probe", dark) != null && z <= src.maxZoom) {
            fetchBlock(z, x, y, dark)?.let { return it }
            // fall through to single-tile fetch if the block path failed
        }

        // Rate-limit network fetches to avoid hot loops on the radio.
        val now = System.currentTimeMillis()
        val wait = MIN_FETCH_GAP_MS - (now - lastFetchAt)
        if (wait > 0) try { Thread.sleep(wait) } catch (_: InterruptedException) {}
        lastFetchAt = System.currentTimeMillis()

        if (src.requiresApiKey && keyForSrc == null) {
            Log.w(TAG, "Tile $key skipped — ${src.displayName} needs an API key")
            return null
        }

        val net = internetNetwork()
        return try {
            val url = URL(src.url(z, x, ((y % max) + max) % max, keyForSrc, traffic, dark))
            val conn = (net?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
            applyProviderHeaders(conn, url)
            conn.connectTimeout = 8_000
            conn.readTimeout = 8_000
            if (conn.responseCode !in 200..299) {
                Log.w(TAG, "Tile $key HTTP ${conn.responseCode} [${src.id}]")
                conn.disconnect(); return null
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            // Only cache a tile that actually DECODES (see upstream note about cache poisoning).
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (bmp == null) {
                Log.w(TAG, "Tile $key decoded null (${bytes.size}B) — not caching")
                return null
            }
            File(dir, key.replace('/', '_') + ".png").writeBytes(bytes)
            bmp
        } catch (e: Exception) {
            Log.w(TAG, "Tile $key fetch failed [${src.id}]: ${e.message}")
            null
        }
    }

    private fun fetchTrafficOverlayTile(
        z: Int,
        x: Int,
        y: Int,
        key: String,
        dark: Boolean,
        tDir: File,
    ): Bitmap? {
        val ttKey = tomtomTrafficKey?.takeIf { it.isNotBlank() } ?: return null
        val max = 1 shl z
        if (y < 0 || y >= max || z > 22) return null

        val now = System.currentTimeMillis()
        val wait = MIN_FETCH_GAP_MS - (now - lastFetchAt)
        if (wait > 0) try { Thread.sleep(wait) } catch (_: InterruptedException) {}
        lastFetchAt = System.currentTimeMillis()

        val net = internetNetwork()
        return try {
            val url = URL(TileSource.tomtomTrafficFlowUrl(z, x, ((y % max) + max) % max, ttKey, dark))
            val conn = (net?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.connectTimeout = 8_000
            conn.readTimeout = 8_000
            if (conn.responseCode !in 200..299) {
                Log.w(TAG, "Traffic tile $key HTTP ${conn.responseCode}")
                conn.disconnect(); return null
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            File(tDir, key.replace('/', '_') + ".png").writeBytes(bytes)
            bmp
        } catch (e: Exception) {
            Log.w(TAG, "Traffic tile $key fetch failed: ${e.message}")
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun internetNetwork(): Network? =
        cm.allNetworks.firstOrNull { n ->
            cm.getNetworkCapabilities(n)?.let {
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            } == true
        }
}
