package com.example.northstar.dash.nav

/** Maneuver glyphs the dash understands. Only CONTINUE (0x0B) is hardware-verified;
 *  the rest are best-effort guesses and must be checked on fw 11.63. Until then
 *  [Maneuver.dashCode] falls back to CONTINUE so the dash never shows a wrong arrow. */
enum class ManeuverType { CONTINUE, TURN_LEFT, TURN_RIGHT, SLIGHT_LEFT, SLIGHT_RIGHT,
    SHARP_LEFT, SHARP_RIGHT, UTURN, ROUNDABOUT, DEPART, ARRIVE;

    companion object {
        /** Map an OSRM step maneuver (type + modifier) to our enum. */
        fun fromOsrm(type: String?, modifier: String?): ManeuverType = when (type) {
            "depart"   -> DEPART
            "arrive"   -> ARRIVE
            "roundabout", "rotary" -> ROUNDABOUT
            "fork", "end of road", "turn", "new name", "continue", "merge", "on ramp", "off ramp" ->
                when (modifier) {
                    "left"         -> TURN_LEFT
                    "right"        -> TURN_RIGHT
                    "slight left"  -> SLIGHT_LEFT
                    "slight right" -> SLIGHT_RIGHT
                    "sharp left"   -> SHARP_LEFT
                    "sharp right"  -> SHARP_RIGHT
                    "uturn"        -> UTURN
                    else           -> CONTINUE
                }
            else -> CONTINUE
        }
    }
}

/** One routing instruction located at a point along the geometry. */
data class Maneuver(
    val type: ManeuverType,
    val instruction: String,
    val location: GeoPoint,
    /** Cumulative distance (m) from the route start to this maneuver's location. */
    val cumulativeMeters: Double,
    /** True when this step is a flyover/elevated road (detected from OSM naming). */
    val flyover: Boolean = false,
) {
    /** Dash maneuver glyph byte. CONTINUE (0x0B) is the only verified value. */
    val dashCode: Int get() = 0x0B // TODO: verify other glyph codes on fw 11.63
}

/** Real-time traffic severity along a segment of [Route.geometry] (Google Maps color tiers). */
enum class CongestionLevel {
    NORMAL,   // Free-flow -> navigation blue (#2E7CF6)
    MODERATE, // Slowing traffic -> vivid yellow/amber (#FFAB00)
    HEAVY,    // Heavy traffic -> vivid red (#EA4335)
    SEVERE,   // Standstill jam / road closure -> deep maroon (#B31412)
}

/** Inclusive vertex-index range `[startIndex..endIndex]` on [Route.geometry] with [level] > NORMAL. */
data class TrafficSpan(
    val startIndex: Int,
    val endIndex: Int,
    val level: CongestionLevel,
)

/** A computed road route from origin to destination. */
data class Route(
    val geometry: List<GeoPoint>,
    val maneuvers: List<Maneuver>,
    val totalMeters: Double,
    val totalSeconds: Double,
    /** Cumulative distance (m) at each geometry vertex — same length as [geometry]. */
    val cumulative: DoubleArray,
    /** Human route summary from OSRM/TomTom/Ola (main road names, e.g. "NH 44; ORR"). */
    val summary: String = "",
    /** Per-segment real-time traffic congestion (from Ola `travel_advisory` or TomTom `sections`). */
    val trafficSpans: List<TrafficSpan> = emptyList(),
    /** Engine that supplied [trafficSpans], e.g. `"Ola"` or `"TomTom"`. */
    val trafficEngine: String = "",
) {
    val destination: GeoPoint? get() = geometry.lastOrNull()

    companion object {
        /**
         * Projects fresh real-time congestion from [freshRoute] onto [targetGeometry] starting at
         * [fromIndex], without altering the rider's active route polyline or turn maneuvers.
         * Segments where [freshRoute] overlaps within 35 m take [freshRoute]'s live level (including
         * clearing back to [CongestionLevel.NORMAL]); non-overlapping branches retain [existingSpans].
         */
        fun projectTrafficSpans(
            targetGeometry: List<GeoPoint>,
            existingSpans: List<TrafficSpan>,
            freshRoute: Route,
            fromIndex: Int = 0,
        ): List<TrafficSpan> {
            val segCount = targetGeometry.size - 1
            if (segCount <= 0) return emptyList()
            val freshGeom = freshRoute.geometry
            if (freshGeom.size < 2) return existingSpans

            // Expand existing levels per segment [i -> i+1]
            val levels = Array(segCount) { CongestionLevel.NORMAL }
            for (sp in existingSpans) {
                val a = sp.startIndex.coerceAtLeast(0)
                val b = sp.endIndex.coerceAtMost(segCount)
                for (i in a until b) {
                    if (sp.level.ordinal > levels[i].ordinal) levels[i] = sp.level
                }
            }

            // Expand freshRoute levels per segment [j -> j+1]
            val freshSegCount = freshGeom.size - 1
            val freshLevels = Array(freshSegCount) { CongestionLevel.NORMAL }
            for (sp in freshRoute.trafficSpans) {
                val a = sp.startIndex.coerceAtLeast(0)
                val b = sp.endIndex.coerceAtMost(freshSegCount)
                for (j in a until b) {
                    if (sp.level.ordinal > freshLevels[j].ordinal) freshLevels[j] = sp.level
                }
            }

            val startSeg = fromIndex.coerceIn(0, segCount - 1)
            for (i in startSeg until segCount) {
                val p0 = targetGeometry[i]
                val p1 = targetGeometry[i + 1]
                val mid = GeoPoint((p0.lat + p1.lat) * 0.5, (p0.lng + p1.lng) * 0.5)
                var bestDist = 35.0
                var matchedLevel: CongestionLevel? = null
                for (j in 0 until freshSegCount) {
                    val f0 = freshGeom[j]
                    val f1 = freshGeom[j + 1]
                    val fMid = GeoPoint((f0.lat + f1.lat) * 0.5, (f0.lng + f1.lng) * 0.5)
                    val d = minOf(
                        GeoPoint.distMeters(mid, f0),
                        GeoPoint.distMeters(mid, f1),
                        GeoPoint.distMeters(mid, fMid),
                    )
                    if (d <= bestDist) {
                        bestDist = d
                        matchedLevel = freshLevels[j]
                    }
                }
                if (matchedLevel != null) {
                    levels[i] = matchedLevel
                }
            }

            val out = ArrayList<TrafficSpan>()
            var i = 0
            while (i < segCount) {
                val lv = levels[i]
                if (lv == CongestionLevel.NORMAL) { i++; continue }
                var k = i + 1
                while (k < segCount && levels[k] == lv) k++
                out.add(TrafficSpan(i, k, lv))
                i = k
            }
            return out
        }
    }
}
