package com.example.northstar.dash.nav

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Ola Maps Directions API client — India-first traffic-aware routing (`POST /routing/v1/directions`),
 * mapped onto the app's [Route] model so navigation, flyover enrichment, and voice guidance
 * work identically across TomTom, Ola Maps, and OSRM.
 */
object OlaRouter {
    private const val TAG = "OlaRouter"
    private const val BASE = "https://api.olamaps.io/routing/v1/directions"
    private const val UA = "WayDash/2.0 (personal motorcycle nav; single user)"
    private val HTML_TAG_REGEX = Regex("<[^>]+>")

    /** HTTP status of the most recent failed call (0 = none/success). */
    @Volatile var lastFailureCode: Int = 0
        private set

    suspend fun routes(from: GeoPoint, to: GeoPoint, apiKey: String): List<Route> =
        withContext(Dispatchers.IO) {
            val url = "$BASE?origin=${from.lat},${from.lng}" +
                "&destination=${to.lat},${to.lng}" +
                "&alternatives=true&steps=true&overview=full&traffic_metadata=true" +
                "&api_key=$apiKey"
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    setFixedLengthStreamingMode(0)
                    setRequestProperty("User-Agent", UA)
                    setRequestProperty("X-Request-Id", UUID.randomUUID().toString())
                    setRequestProperty("Accept", "application/json")
                    connectTimeout = 12_000
                    readTimeout = 12_000
                }
                conn.outputStream.close()
                val code = conn.responseCode
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
                conn.disconnect()
                if (code !in 200..299) {
                    lastFailureCode = code
                    Log.w(TAG, "HTTP $code: ${body.take(200)}")
                    return@withContext emptyList()
                }
                lastFailureCode = 0
                parse(body).also { Log.i(TAG, "Ola Maps returned ${it.size} route(s)") }
            } catch (e: Exception) {
                lastFailureCode = -1
                Log.w(TAG, "routes() failed: ${e.message}")
                emptyList()
            }
        }

    internal fun parse(json: String): List<Route> {
        val root = JSONObject(json)
        val routesArr = root.optJSONArray("routes") ?: return emptyList()
        return (0 until routesArr.length()).mapNotNull { i ->
            runCatching { parseOne(routesArr.getJSONObject(i)) }.getOrNull()
        }
    }

    private fun parseOne(r: JSONObject): Route? {
        val polyStr = r.optJSONObject("overview_polyline")?.optString("points")?.takeIf { it.isNotBlank() }
            ?: r.optString("overview_polyline").takeIf { it.isNotBlank() }
        val geometry = if (polyStr != null) {
            PolylineCodec.decode(polyStr)
        } else {
            emptyList()
        }
        if (geometry.size < 2) return null

        var totalDist = 0.0
        var totalDur = 0.0
        val rawSteps = ArrayList<RawStep>()
        val legs = r.optJSONArray("legs")
        if (legs != null) {
            for (li in 0 until legs.length()) {
                val leg = legs.getJSONObject(li)
                totalDist += readMetricValue(leg, "distance")
                totalDur += readMetricValue(leg, "duration_in_traffic").takeIf { it > 0.0 }
                    ?: readMetricValue(leg, "duration")
                val steps = leg.optJSONArray("steps") ?: continue
                for (si in 0 until steps.length()) {
                    val step = steps.getJSONObject(si)
                    val startObj = step.optJSONObject("start_location")
                    val pt = if (startObj != null) {
                        val lat = startObj.optDouble("lat", startObj.optDouble("latitude", Double.NaN))
                        val lng = startObj.optDouble("lng", startObj.optDouble("longitude", Double.NaN))
                        if (!lat.isNaN() && !lng.isNaN()) GeoPoint(lat, lng) else null
                    } else null
                    rawSteps.add(
                        RawStep(
                            instruction = step.optString("instructions")
                                .ifBlank { step.optString("html_instructions") },
                            maneuver = step.optString("maneuver"),
                            roadName = step.optString("name"),
                            location = pt,
                        )
                    )
                }
            }
        }
        return buildRouteFromParsed(
            encodedPolyline = null,
            decodedGeometry = geometry,
            totalDistMeters = totalDist,
            totalDurationSec = totalDur,
            summary = r.optString("summary").trim(),
            steps = rawSteps,
            travelAdvisory = r.optString("travel_advisory").trim(),
        )
    }

    internal data class RawStep(
        val instruction: String,
        val maneuver: String,
        val roadName: String = "",
        val location: GeoPoint? = null,
    )

    /**
     * Parses Ola Maps' `travel_advisory` string (`"0,5,0|5,9,10|9,10,5|...|237,238,15"`),
     * returned when `traffic_metadata=true`, into contiguous [TrafficSpan]s along [pointCount] vertices:
     *  • `0`      → [CongestionLevel.NORMAL] (blue navigation line)
     *  • `1..7`   (`5`)  → [CongestionLevel.MODERATE] (yellow / amber slow traffic)
     *  • `8..12`  (`10`) → [CongestionLevel.HEAVY] (red heavy congestion)
     *  • `>= 13`  (`15+`)→ [CongestionLevel.SEVERE] (dark-red gridlock)
     */
    internal fun parseTravelAdvisory(advisory: String?, pointCount: Int): List<TrafficSpan> {
        if (advisory.isNullOrBlank() || pointCount < 2) return emptyList()
        val maxIdx = pointCount - 1
        val out = ArrayList<TrafficSpan>()
        for (token in advisory.split('|')) {
            if (token.isBlank()) continue
            val parts = token.split(',')
            if (parts.size < 3) continue
            val a = parts[0].trim().toIntOrNull()?.coerceIn(0, maxIdx) ?: continue
            val b = parts[1].trim().toIntOrNull()?.coerceIn(0, maxIdx) ?: continue
            val code = parts[2].trim().toIntOrNull() ?: continue
            if (b <= a) continue
            val level = when {
                code <= 0      -> CongestionLevel.NORMAL
                code <= 7      -> CongestionLevel.MODERATE
                code <= 12     -> CongestionLevel.HEAVY
                else           -> CongestionLevel.SEVERE
            }
            if (level == CongestionLevel.NORMAL) continue
            val last = out.lastOrNull()
            if (last != null && last.level == level && a <= last.endIndex) {
                out[out.lastIndex] = last.copy(endIndex = maxOf(last.endIndex, b))
            } else {
                out.add(TrafficSpan(a, b, level))
            }
        }
        return out
    }

    internal fun buildRouteFromParsed(
        encodedPolyline: String?,
        decodedGeometry: List<GeoPoint>? = null,
        totalDistMeters: Double,
        totalDurationSec: Double,
        summary: String,
        steps: List<RawStep>,
        travelAdvisory: String? = null,
    ): Route? {
        val geometry = decodedGeometry ?: encodedPolyline?.let { PolylineCodec.decode(it) }.orEmpty()
        if (geometry.size < 2) return null

        val cum = DoubleArray(geometry.size)
        for (i in 1 until geometry.size) {
            cum[i] = cum[i - 1] + GeoPoint.distMeters(geometry[i - 1], geometry[i])
        }

        val maneuvers = ArrayList<Maneuver>()
        for (step in steps) {
            val loc = step.location ?: geometry.first()
            val cleanInstr = step.instruction
                .replace(HTML_TAG_REGEX, " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            val type = mapManeuver(step.maneuver, cleanInstr)
            val elevatedHint = FlyoverDetector.hint(cleanInstr, step.roadName)
            maneuvers.add(
                Maneuver(
                    type = type,
                    instruction = elevatedHint
                        ?: cleanInstr.ifBlank { type.name.lowercase().replace('_', ' ') },
                    location = loc,
                    cumulativeMeters = nearestCumulative(loc, geometry, cum),
                    flyover = elevatedHint != null,
                )
            )
        }
        if (maneuvers.none { it.type == ManeuverType.ARRIVE }) {
            maneuvers.add(
                Maneuver(
                    type = ManeuverType.ARRIVE,
                    instruction = "Arrive at destination",
                    location = geometry.last(),
                    cumulativeMeters = cum.last(),
                )
            )
        }

        val trafficSpans = parseTravelAdvisory(travelAdvisory, geometry.size)
        var heavyMeters = 0.0
        var modMeters = 0.0
        for (sp in trafficSpans) {
            val d = (cum[sp.endIndex] - cum[sp.startIndex]).coerceAtLeast(0.0)
            if (sp.level == CongestionLevel.HEAVY || sp.level == CongestionLevel.SEVERE) heavyMeters += d
            else if (sp.level == CongestionLevel.MODERATE) modMeters += d
        }
        val trafficNote = when {
            heavyMeters >= 500.0 -> "Heavy traffic"
            modMeters + heavyMeters >= 1_000.0 -> "Moderate traffic"
            else -> null
        }
        val enrichedSummary = listOfNotNull(summary.takeIf { it.isNotBlank() }, trafficNote)
            .joinToString(" · ")

        return Route(
            geometry = geometry,
            maneuvers = maneuvers,
            totalMeters = if (totalDistMeters > 0.0) totalDistMeters else cum.last(),
            totalSeconds = totalDurationSec,
            cumulative = cum,
            summary = enrichedSummary,
            trafficSpans = trafficSpans,
            trafficEngine = "Ola",
        )
    }

    private fun readMetricValue(obj: JSONObject, key: String): Double {
        val nested = obj.optJSONObject(key)
        if (nested != null) return nested.optDouble("value", 0.0)
        return obj.optDouble(key, 0.0)
    }

    internal fun mapManeuver(man: String, instr: String): ManeuverType {
        val m = man.lowercase().trim()
        val text = "$m ${instr.lowercase()}"
        return when {
            m == "depart" || m == "head" -> ManeuverType.DEPART
            m == "arrive" || m.contains("destination") -> ManeuverType.ARRIVE
            m.contains("roundabout") || m.contains("rotary") || text.contains("roundabout") -> ManeuverType.ROUNDABOUT
            m.contains("uturn") || m.contains("u-turn") || text.contains("u-turn") -> ManeuverType.UTURN
            m.contains("sharp-left") || m.contains("sharp left") -> ManeuverType.SHARP_LEFT
            m.contains("sharp-right") || m.contains("sharp right") -> ManeuverType.SHARP_RIGHT
            m.contains("slight-left") || m.contains("slight left") || m.contains("keep-left") || m.contains("ramp-left") || m.contains("fork-left") -> ManeuverType.SLIGHT_LEFT
            m.contains("slight-right") || m.contains("slight right") || m.contains("keep-right") || m.contains("ramp-right") || m.contains("fork-right") -> ManeuverType.SLIGHT_RIGHT
            m.contains("left") -> ManeuverType.TURN_LEFT
            m.contains("right") -> ManeuverType.TURN_RIGHT
            else -> ManeuverType.CONTINUE
        }
    }

    private fun nearestCumulative(p: GeoPoint, geom: List<GeoPoint>, cum: DoubleArray): Double {
        var best = 0.0
        var bestD = Double.MAX_VALUE
        for (i in geom.indices) {
            val d = GeoPoint.distMeters(p, geom[i])
            if (d < bestD) { bestD = d; best = cum[i] }
        }
        return best
    }
}
