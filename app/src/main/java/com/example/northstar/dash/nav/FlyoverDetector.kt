package com.example.northstar.dash.nav

/**
 * India-aware elevated-road detection from road/step names. Routing APIs give us NAMES,
 * not OSM structure tags, and Indian naming is wildly inconsistent: "Silk Board Flyover",
 * "Fly Over", "Hebbal ROB" (road over-bridge), "KR Puram Br"/"Brg", "Elevated Tollway",
 * "Viaduct", "Overbridge". One naive contains("flyover") missed most of these — this
 * matcher covers the observed variants with word boundaries so e.g. "Br" can't false-
 * positive on "Brigade Road".
 *
 * RUB ("road under bridge") and "Underpass" are deliberately treated as their own hint —
 * telling a rider to "take the flyover" at an underpass would be exactly wrong.
 */
object FlyoverDetector {

    /** Hint label for an elevated/bridge/underpass/underground/service-road step, or null when none applies. */
    fun hint(vararg names: String?): String? {
        val text = names.filterNotNull().joinToString(" ").lowercase()
        if (text.isBlank()) return null
        return when {
            SERVICE_RD.containsMatchIn(text)  -> "Keep to service road"
            UNDERGROUND.containsMatchIn(text) -> "Keep to the underground"
            UNDERPASS.containsMatchIn(text)   -> "Keep to the underpass"
            FLYOVER.containsMatchIn(text)     -> "Take the flyover"
            BRIDGE.containsMatchIn(text)      -> "Take the bridge"
            else -> null
        }
    }

    /**
     * Ultra-compact 1-word label for the round Tripper Dash top dome pill so it never truncates
     * with an ellipsis (`…`), while full spoken guidance remains in [Maneuver.instruction].
     */
    fun shortPillLabel(instruction: String): String {
        val lower = instruction.lowercase()
        return when {
            UNDERGROUND.containsMatchIn(lower) -> "Underground"
            UNDERPASS.containsMatchIn(lower)   -> "Underpass"
            SERVICE_RD.containsMatchIn(lower) || lower.contains("service") -> "Service road"
            FLYOVER.containsMatchIn(lower)     -> "Flyover"
            BRIDGE.containsMatchIn(lower)      -> "Bridge"
            else                               -> "Flyover"
        }
    }

    /** True when [hint] would produce any grade-separated road guidance. */
    fun isElevated(vararg names: String?): Boolean = hint(*names) != null

    // "flyover", "fly over", "fly-over", "overbridge", "over bridge", "ROB",
    // "elevated" (Elevated Expressway/Corridor/Tollway), "viaduct", "overpass"
    private val FLYOVER = Regex(
        "\\bfly[ -]?over\\b|\\bover[ -]?bridge\\b|\\bover[ -]?pass\\b|\\brob\\b|\\belevated\\b|\\bviaduct\\b"
    )

    // "bridge", plus the Indian map abbreviations the user has seen: "brg", "br." / "br"
    private val BRIDGE = Regex(
        "\\bbridge\\b|\\bbrg\\b|\\bbr\\.?\\b"
    )

    // "RUB" (road under bridge), "underpass", "underbridge", "subway" (e.g. Andheri Subway)
    private val UNDERPASS = Regex(
        "\\brub\\b|\\bunder[ -]?pass\\b|\\bunder[ -]?bridge\\b|\\bsub[ -]?way\\b"
    )

    // "underground" / "tunnel"
    private val UNDERGROUND = Regex(
        "\\bunder[ -]?ground\\b|\\btunnel\\b"
    )

    // Explicit parallel ground slip/service road alongside an arterial highway/flyover
    private val SERVICE_RD = Regex(
        "\\bservice[ -]?r(?:oa)?d\\b|\\bslip[ -]?r(?:oa)?d\\b"
    )
}
