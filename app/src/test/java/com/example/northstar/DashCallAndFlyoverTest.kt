package com.example.northstar

import android.app.Notification
import com.example.northstar.dash.FastReconnectManager
import com.example.northstar.dash.nav.FlyoverDetector
import com.example.northstar.dash.nav.FlyoverRouteEnricher
import com.example.northstar.dash.nav.GeoPoint
import com.example.northstar.dash.nav.Maneuver
import com.example.northstar.dash.nav.ManeuverType
import com.example.northstar.dash.nav.Route
import com.example.northstar.media.NorthstarNotificationListener
import com.example.northstar.media.NorthstarNotificationListener.CallState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DashCallAndFlyoverTest {

    @Test
    fun whatsappIncomingCallWithoutCallStyle_isDetectedAsIncoming() {
        // Real Android 12+ bug: WhatsApp custom call notifications often omit CallStyle
        // so EXTRA_CALL_TYPE defaults to 0.
        val state = NorthstarNotificationListener.classifyCallState(
            callTypeExtra = 0,
            combinedTextLower = "incoming voice call",
            actionTitlesLower = listOf("decline", "answer"),
            hasFullScreenIntent = true,
            flags = Notification.FLAG_ONGOING_EVENT,
            isCategoryCall = true,
        )
        assertEquals(CallState.INCOMING, state)
    }

    @Test
    fun whatsappIncomingVideoCallWithFullScreenIntentOnly_isDetectedAsIncoming() {
        val state = NorthstarNotificationListener.classifyCallState(
            callTypeExtra = 0,
            combinedTextLower = "whatsapp video",
            actionTitlesLower = emptyList(),
            hasFullScreenIntent = true,
            flags = Notification.FLAG_ONGOING_EVENT,
            isCategoryCall = false,
        )
        assertEquals(CallState.INCOMING, state)
    }

    @Test
    fun whatsappOngoingAndMissedCalls_doNotShowIncomingBanner() {
        val ongoing = NorthstarNotificationListener.classifyCallState(
            callTypeExtra = 0,
            combinedTextLower = "ongoing voice call 00:42",
            actionTitlesLower = listOf("hang up"),
            hasFullScreenIntent = false,
            flags = Notification.FLAG_ONGOING_EVENT,
            isCategoryCall = true,
        )
        assertEquals(CallState.ONGOING_OR_OUTGOING, ongoing)

        val missed = NorthstarNotificationListener.classifyCallState(
            callTypeExtra = 0,
            combinedTextLower = "missed voice call",
            actionTitlesLower = listOf("call back", "message"),
            hasFullScreenIntent = false,
            flags = 0,
            isCategoryCall = true,
        )
        assertEquals(CallState.ENDED_OR_MISSED, missed)
    }

    @Test
    fun whatsappLockscreenRedactedAndGenericCustomCallCards_areDetectedAsIncomingUntilAnswered() {
        // Android 15/16 lockscreen sensitive-notification masking on Nothing Phone 3:
        // text becomes "contents hidden", actions/fullScreenIntent are stripped,
        // leaving CATEGORY_CALL + FLAG_ONGOING_EVENT.
        val redactedLocked = NorthstarNotificationListener.classifyCallState(
            callTypeExtra = 0,
            combinedTextLower = "whatsapp contents hidden",
            actionTitlesLower = emptyList(),
            hasFullScreenIntent = false,
            flags = Notification.FLAG_ONGOING_EVENT,
            isCategoryCall = true,
        )
        assertEquals(CallState.INCOMING, redactedLocked)

        // Newer WhatsApp custom RemoteViews card showing "Voice call" without "Incoming"
        val customVoiceCard = NorthstarNotificationListener.classifyCallState(
            callTypeExtra = 0,
            combinedTextLower = "rahul sharma voice call",
            actionTitlesLower = emptyList(),
            hasFullScreenIntent = false,
            flags = Notification.FLAG_ONGOING_EVENT,
            isCategoryCall = false,
        )
        assertEquals(CallState.INCOMING, customVoiceCard)

        // Once answered (AudioManager switches to MODE_IN_COMMUNICATION), banner clears immediately
        val answered = NorthstarNotificationListener.classifyCallState(
            callTypeExtra = 0,
            combinedTextLower = "whatsapp contents hidden",
            actionTitlesLower = emptyList(),
            hasFullScreenIntent = false,
            flags = Notification.FLAG_ONGOING_EVENT,
            isCategoryCall = true,
            audioMode = android.media.AudioManager.MODE_IN_COMMUNICATION,
        )
        assertEquals(CallState.ONGOING_OR_OUTGOING, answered)
    }

    @Test
    fun flyoverEnricher_detectsUnnamedStraightFlyoverAndIgnoresCrossBridge() {
        // 1 km due-east corridor along Outer Ring Road (no "Flyover" in road name, no turn steps)
        val pts = (0..20).map { i -> GeoPoint(12.9200, 77.6400 + i * 0.00045) } // ~50 m per vertex -> ~1000 m
        val cum = DoubleArray(pts.size)
        for (i in 1 until pts.size) cum[i] = cum[i - 1] + GeoPoint.distMeters(pts[i - 1], pts[i])
        val baseRoute = Route(
            geometry = pts,
            maneuvers = listOf(
                Maneuver(ManeuverType.DEPART, "Head out on Outer Ring Road", pts.first(), 0.0),
                Maneuver(ManeuverType.ARRIVE, "Arrive", pts.last(), cum.last()),
            ),
            totalMeters = cum.last(),
            totalSeconds = 90.0,
            cumulative = cum,
        )

        val tileKey = FlyoverRouteEnricher.latLngToTile(12.9200, 77.6430, 14)
        // Aligned 250 m bridge from ~350 m to ~600 m along the corridor
        val alignedBridge = FlyoverRouteEnricher.BrunnelSeg(
            kind = FlyoverRouteEnricher.Kind.BRIDGE,
            majorRoad = true,
            minLat = 12.9196, maxLat = 12.9204,
            minLng = 77.6428, maxLng = 77.6460,
            aLat = 12.9200, aLng = 77.64315,
            bLat = 12.9200, bLng = 77.64540,
            bearingDeg = 90f,
        )
        // Perpendicular overpass crossing north-south at ~200 m (must NOT trigger!)
        val crossBridge = FlyoverRouteEnricher.BrunnelSeg(
            kind = FlyoverRouteEnricher.Kind.BRIDGE,
            majorRoad = true,
            minLat = 12.9190, maxLat = 12.9210,
            minLng = 77.6414, maxLng = 77.6422,
            aLat = 12.9192, aLng = 77.6418,
            bLat = 12.9208, bLng = 77.6418,
            bearingDeg = 0f,
        )

        val enriched = FlyoverRouteEnricher.enrichSingleRoute(
            baseRoute,
            mapOf(tileKey to listOf(crossBridge, alignedBridge)),
        )

        val flyovers = enriched.maneuvers.filter { it.flyover }
        assertEquals(1, flyovers.size)
        assertEquals("Take the flyover", flyovers[0].instruction)
        // Anchored ~65 m before the bridge start (~343 m -> ~278 m)
        assertTrue("Expected anchor around 240..320 m, got ${flyovers[0].cumulativeMeters}",
            flyovers[0].cumulativeMeters in 240.0..320.0)
    }

    @Test
    fun flyoverEnricher_detectsServiceRoadAlongsideParallelFlyover() {
        // Ground-level route running 16 m north (left in LHT eastbound) of an elevated flyover
        val pts = (0..20).map { i -> GeoPoint(12.920145, 77.6400 + i * 0.00045) }
        val cum = DoubleArray(pts.size)
        for (i in 1 until pts.size) cum[i] = cum[i - 1] + GeoPoint.distMeters(pts[i - 1], pts[i])
        val baseRoute = Route(
            geometry = pts,
            maneuvers = listOf(
                Maneuver(ManeuverType.DEPART, "Head out", pts.first(), 0.0),
                Maneuver(ManeuverType.ARRIVE, "Arrive", pts.last(), cum.last()),
            ),
            totalMeters = cum.last(),
            totalSeconds = 90.0,
            cumulative = cum,
        )
        val tileKey = FlyoverRouteEnricher.latLngToTile(12.9200, 77.6430, 14)
        val parallelFlyover = FlyoverRouteEnricher.BrunnelSeg(
            kind = FlyoverRouteEnricher.Kind.BRIDGE,
            majorRoad = true,
            minLat = 12.9196, maxLat = 12.9205,
            minLng = 77.6425, maxLng = 77.6462,
            aLat = 12.9200, aLng = 77.6428,
            bLat = 12.9200, bLng = 77.6458,
            bearingDeg = 90f,
        )

        val enriched = FlyoverRouteEnricher.enrichSingleRoute(
            baseRoute,
            mapOf(tileKey to listOf(parallelFlyover)),
        )
        val elevated = enriched.maneuvers.filter { it.flyover }
        assertEquals(1, elevated.size)
        assertEquals("Keep to service road", elevated[0].instruction)
        assertFalse(elevated[0].instruction.contains("Take the flyover"))
    }

    @Test
    fun flyoverDetector_textPatternsAndShortDashPillLabels() {
        assertEquals("Take the flyover", FlyoverDetector.hint("Hebbal ROB"))
        assertEquals("Keep to the underpass", FlyoverDetector.hint("Kundalahalli Underpass"))
        assertEquals("Keep to the underground", FlyoverDetector.hint("MG Road Underground Tunnel"))
        assertEquals("Keep to service road", FlyoverDetector.hint("Outer Ring Road Service Rd"))

        // Short 1-word top pill labels on the round Tripper Dash (never truncated with ellipsis)
        assertEquals("Flyover", FlyoverDetector.shortPillLabel("Take the flyover"))
        assertEquals("Underpass", FlyoverDetector.shortPillLabel("Keep to the underpass"))
        assertEquals("Underground", FlyoverDetector.shortPillLabel("Keep to the underground"))
        assertEquals("Bridge", FlyoverDetector.shortPillLabel("Take the bridge"))
        assertEquals("Service road", FlyoverDetector.shortPillLabel("Keep to service road"))
    }

    @Test
    fun batteryGuard_nonBikeBluetoothDevicesDoNotWakeAutoConnect() {
        val major = android.bluetooth.BluetoothClass.Device.Major::class.java
        fun m(name: String) = major.getField(name).getInt(null)
        // Watches, phones, laptops, keyboards never wake the bike-Wi-Fi hunt…
        for (cls in listOf("WEARABLE", "HEALTH", "PHONE", "COMPUTER", "PERIPHERAL", "IMAGING", "TOY")) {
            assertFalse(cls, FastReconnectManager.isWakeRelevantBtMajorClass(m(cls), nameLooksBikeRelated = false))
        }
        // …unless the name is bike/helmet related.
        assertTrue(FastReconnectManager.isWakeRelevantBtMajorClass(m("WEARABLE"), nameLooksBikeRelated = true))
        // Audio (helmet intercoms), unknown class, and unreadable class still wake it.
        assertTrue(FastReconnectManager.isWakeRelevantBtMajorClass(m("AUDIO_VIDEO"), nameLooksBikeRelated = false))
        assertTrue(FastReconnectManager.isWakeRelevantBtMajorClass(m("UNCATEGORIZED"), nameLooksBikeRelated = false))
        assertTrue(FastReconnectManager.isWakeRelevantBtMajorClass(null, nameLooksBikeRelated = false))
    }

    @Test
    fun batteryGuard_rxWatchdogExpiresEvenWhenFirstFrameWasNeverAcked() {
        val t0 = 1_000_000L
        // Post-ack: healthy within 6s, expired past 6s
        assertFalse(com.example.northstar.dash.DashSession.isRxWatchdogExpired(t0 + 5_000L, loggedFirstAck = true, lastRxMs = t0, streamingStartedMs = t0))
        assertTrue(com.example.northstar.dash.DashSession.isRxWatchdogExpired(t0 + 7_000L, loggedFirstAck = true, lastRxMs = t0, streamingStartedMs = t0))

        // Never acked a frame: grace window up to 20s, then expires so GPS/encoder/locks stop
        assertFalse(com.example.northstar.dash.DashSession.isRxWatchdogExpired(t0 + 15_000L, loggedFirstAck = false, lastRxMs = 0L, streamingStartedMs = t0))
        assertTrue(com.example.northstar.dash.DashSession.isRxWatchdogExpired(t0 + 21_000L, loggedFirstAck = false, lastRxMs = 0L, streamingStartedMs = t0))
        // Non-ack packets keep the grace window alive, but once they stop for >20s it expires
        assertFalse(com.example.northstar.dash.DashSession.isRxWatchdogExpired(t0 + 25_000L, loggedFirstAck = false, lastRxMs = t0 + 10_000L, streamingStartedMs = t0))
        assertTrue(com.example.northstar.dash.DashSession.isRxWatchdogExpired(t0 + 31_000L, loggedFirstAck = false, lastRxMs = t0 + 10_000L, streamingStartedMs = t0))
    }

    @Test
    fun pocketAutoConnect_bootScheduleAndScanRateLimiterStayWithinAndroidQuota() {
        val checks = FastReconnectManager.buildPostIgnitionCheckDelaysSec()
        val scans = FastReconnectManager.buildWifiScanTriggerDelaysSec()
        val motionScans = FastReconnectManager.buildMotionScanTriggerDelaysSec()

        // Must span to 60s to catch helmet-first BT link + Tripper Dash Linux cold boot
        assertTrue(checks.last() >= 58L)
        assertTrue(scans.last() >= 45L)
        // Android allows at most 4 background startScan() calls per 2-minute window
        assertTrue(scans.size <= 4)
        // Motion wake uses up to 3 scans spanning ~40s for pure RE_* pocket auto-connect
        assertTrue(motionScans.size <= 3)
        assertTrue(motionScans.last() >= 38L)

        val history = mutableListOf<Long>()
        val t0 = 1_000_000L
        for (sec in scans) {
            assertTrue(
                "Expected scan at +${sec}s to be permitted",
                FastReconnectManager.canTriggerBackgroundWifiScan(t0 + sec * 1_000L, history),
            )
        }
        // 5th scan within 2 minutes must be throttled
        assertFalse(FastReconnectManager.canTriggerBackgroundWifiScan(t0 + 60_000L, history))
        // After >125s from the first scan (+4s), scans are permitted again
        assertTrue(FastReconnectManager.canTriggerBackgroundWifiScan(t0 + 135_000L, history))
    }

    @Test
    fun pocketAutoConnect_cooldownGatesRespectManualDisconnectAndForegroundOverride() {
        val now = 500_000L
        // Manual disconnect blocks even foreground auto-trigger within 120s
        assertFalse(
            FastReconnectManager.shouldAllowAutoConnect(
                wirelessAutoEnabled = true,
                nowMs = now,
                lastManualDisconnectMs = now - 30_000L,
                lastSessionEndMs = 0L,
                lastAutoTriggerMs = 0L,
                fromForeground = true,
                forScanResult = false,
                minTriggerGapMs = 3_000L,
            )
        )
        // Fresh pocket trigger with no prior session end is allowed
        assertTrue(
            FastReconnectManager.shouldAllowAutoConnect(
                wirelessAutoEnabled = true,
                nowMs = now,
                lastManualDisconnectMs = 0L,
                lastSessionEndMs = 0L,
                lastAutoTriggerMs = 0L,
                fromForeground = false,
                forScanResult = true,
                minTriggerGapMs = 10_000L,
            )
        )
        // Post-ride session cooldown blocks cached background scan within 45s, but foreground bypasses it
        assertFalse(
            FastReconnectManager.shouldAllowAutoConnect(
                wirelessAutoEnabled = true,
                nowMs = now,
                lastManualDisconnectMs = 0L,
                lastSessionEndMs = now - 20_000L,
                lastAutoTriggerMs = 0L,
                fromForeground = false,
                forScanResult = true,
                minTriggerGapMs = 10_000L,
            )
        )
        assertTrue(
            FastReconnectManager.shouldAllowAutoConnect(
                wirelessAutoEnabled = true,
                nowMs = now,
                lastManualDisconnectMs = 0L,
                lastSessionEndMs = now - 20_000L,
                lastAutoTriggerMs = 0L,
                fromForeground = true,
                forScanResult = true,
                minTriggerGapMs = 10_000L,
            )
        )
    }

    @Test
    fun pocketAutoConnect_passiveScanGateAndDashSubnet() {
        val t0 = 900_000L
        // Home/office validated Wi-Fi: NEVER reads scanResults while idle (0 location ops)
        assertFalse(
            FastReconnectManager.shouldReadPassiveScanResults(
                wirelessAutoEnabled = true,
                stage = com.example.northstar.viewmodel.ConnStage.OFFLINE,
                onValidatedInternetWifi = true,
                hasPairedSsid = true,
                nowMs = t0,
                activeWakeWindowUntilMs = 0L,
                lastReadMs = 0L,
            )
        )
        // Outdoors / off home Wi-Fi with paired SSID: allowed even without a BT wake window (throttled 20s)
        assertTrue(
            FastReconnectManager.shouldReadPassiveScanResults(
                wirelessAutoEnabled = true,
                stage = com.example.northstar.viewmodel.ConnStage.OFFLINE,
                onValidatedInternetWifi = false,
                hasPairedSsid = true,
                nowMs = t0,
                activeWakeWindowUntilMs = 0L,
                lastReadMs = 0L,
            )
        )
        assertFalse(
            FastReconnectManager.shouldReadPassiveScanResults(
                wirelessAutoEnabled = true,
                stage = com.example.northstar.viewmodel.ConnStage.OFFLINE,
                onValidatedInternetWifi = false,
                hasPairedSsid = true,
                nowMs = t0 + 10_000L,
                activeWakeWindowUntilMs = 0L,
                lastReadMs = t0,
            )
        )
        assertTrue(
            FastReconnectManager.shouldReadPassiveScanResults(
                wirelessAutoEnabled = true,
                stage = com.example.northstar.viewmodel.ConnStage.OFFLINE,
                onValidatedInternetWifi = false,
                hasPairedSsid = true,
                nowMs = t0 + 21_000L,
                activeWakeWindowUntilMs = 0L,
                lastReadMs = t0,
            )
        )
        // Active wake window allows faster 5s cadence
        assertTrue(
            FastReconnectManager.shouldReadPassiveScanResults(
                wirelessAutoEnabled = true,
                stage = com.example.northstar.viewmodel.ConnStage.OFFLINE,
                onValidatedInternetWifi = false,
                hasPairedSsid = true,
                nowMs = t0 + 6_000L,
                activeWakeWindowUntilMs = t0 + 60_000L,
                lastReadMs = t0,
            )
        )
        // Dash subnet helper catches Tripper DHCP addresses
        assertTrue(FastReconnectManager.isDashSubnetAddress("192.168.1.42"))
        assertTrue(FastReconnectManager.isDashSubnetAddress("192.168.43.1"))
        assertFalse(FastReconnectManager.isDashSubnetAddress("10.0.0.5"))
    }

    @Test
    fun android17_fourStateConnectivity_findHubMask_andAnchoredWifiCdmRegex() {
        // 1. 4-state connectivity model: WIFI_OCCUPIED must prevent re-arming broad demand on unresolved Wi-Fi
        assertEquals(
            FastReconnectManager.ConnectivityState.INDOOR_QUIET,
            FastReconnectManager.classifyConnectivityState(
                inActiveDashSession = false,
                anyWifiConnected = true,
                hasTrustedValidatedInternetWifi = true,
                onBikeWifi = false,
            ),
        )
        assertEquals(
            FastReconnectManager.ConnectivityState.WIFI_OCCUPIED,
            FastReconnectManager.classifyConnectivityState(
                inActiveDashSession = false,
                anyWifiConnected = true,
                hasTrustedValidatedInternetWifi = false,
                onBikeWifi = false,
            ),
        )
        assertEquals(
            FastReconnectManager.ConnectivityState.OUTDOOR_ARMED,
            FastReconnectManager.classifyConnectivityState(
                inActiveDashSession = false,
                anyWifiConnected = false,
                hasTrustedValidatedInternetWifi = false,
                onBikeWifi = false,
            ),
        )
        assertEquals(
            FastReconnectManager.ConnectivityState.DASH_SESSION,
            FastReconnectManager.classifyConnectivityState(
                inActiveDashSession = false,
                anyWifiConnected = true,
                hasTrustedValidatedInternetWifi = false,
                onBikeWifi = true,
            ),
        )

        // 2. Google Find Hub 0xFEAA service-data mask (0x40 normal & 0x41 separated only)
        assertTrue(FastReconnectManager.isFindHubServiceDataFrame(0x40.toByte()))
        assertTrue(FastReconnectManager.isFindHubServiceDataFrame(0x41.toByte()))
        assertFalse(FastReconnectManager.isFindHubServiceDataFrame(0x00.toByte())) // Eddystone UID
        assertFalse(FastReconnectManager.isFindHubServiceDataFrame(0x10.toByte())) // Eddystone URL
        assertFalse(FastReconnectManager.isFindHubServiceDataFrame(0x20.toByte())) // Eddystone TLM
        assertFalse(FastReconnectManager.isFindHubServiceDataFrame(0x30.toByte())) // Eddystone EID

        // 3. Anchored WifiDeviceFilter regex (\A...\z) rejects substring matches under Matcher.find()
        val pat = com.example.northstar.dash.DashWifiCompanionHelper.exactSsidPattern("RE_8TYT_250107")
        assertTrue(pat.matcher("RE_8TYT_250107").find())
        assertFalse(pat.matcher("RE_8TYT_250107_EXT").find())
        assertFalse(pat.matcher("MY_RE_8TYT_250107").find())
    }

    @Test
    fun fastAuthRecovery_reburstsFullBeforePubkeyAndRetransmitsOrResetsKeyAfterPubkey() {
        val t0 = 10_000L
        // Before pubkey arrives: NONE before 1.0s, REBURST_FULL at/after 1.0s
        assertEquals(
            com.example.northstar.dash.DashSession.AuthWaitAction.NONE,
            com.example.northstar.dash.DashSession.nextAuthAction(
                nowMs = t0 + 700L,
                hasPubKey = false,
                keySentAtMs = 0L,
                keyResent = false,
                lastReburstMs = t0,
            ),
        )
        assertEquals(
            com.example.northstar.dash.DashSession.AuthWaitAction.REBURST_FULL,
            com.example.northstar.dash.DashSession.nextAuthAction(
                nowMs = t0 + com.example.northstar.dash.DashSession.REBURST_INTERVAL_MS,
                hasPubKey = false,
                keySentAtMs = 0L,
                keyResent = false,
                lastReburstMs = t0,
            ),
        )

        // After pubkey arrives and q3c.d is sent: wait until 900ms, resend once, reset at 2200ms
        val keyAt = t0 + 300L
        assertEquals(
            com.example.northstar.dash.DashSession.AuthWaitAction.NONE,
            com.example.northstar.dash.DashSession.nextAuthAction(
                nowMs = keyAt + 500L,
                hasPubKey = true,
                keySentAtMs = keyAt,
                keyResent = false,
                lastReburstMs = t0,
            ),
        )
        assertEquals(
            com.example.northstar.dash.DashSession.AuthWaitAction.RESEND_KEY,
            com.example.northstar.dash.DashSession.nextAuthAction(
                nowMs = keyAt + com.example.northstar.dash.DashSession.KEY_RESEND_DELAY_MS,
                hasPubKey = true,
                keySentAtMs = keyAt,
                keyResent = false,
                lastReburstMs = t0,
            ),
        )
        // Once resent, stay quiet until KEY_RESET_DELAY_MS
        assertEquals(
            com.example.northstar.dash.DashSession.AuthWaitAction.NONE,
            com.example.northstar.dash.DashSession.nextAuthAction(
                nowMs = keyAt + 1_200L,
                hasPubKey = true,
                keySentAtMs = keyAt,
                keyResent = true,
                lastReburstMs = t0,
            ),
        )
        // If 07 01 01 still hasn't arrived by KEY_RESET_DELAY_MS, reset RSA and re-burst
        assertEquals(
            com.example.northstar.dash.DashSession.AuthWaitAction.RESET_AND_REBURST,
            com.example.northstar.dash.DashSession.nextAuthAction(
                nowMs = keyAt + com.example.northstar.dash.DashSession.KEY_RESET_DELAY_MS,
                hasPubKey = true,
                keySentAtMs = keyAt,
                keyResent = true,
                lastReburstMs = t0,
            ),
        )
    }

    @Test
    fun tileSources_buildGoogleTrafficTomTomAndOlaMapsLightAndDarkUrlsCorrectly() {
        val gPlain = com.example.northstar.dash.map.TileSource.GOOGLE.url(15, 23444, 15226, liveTraffic = false)
        assertTrue(gPlain.contains("lyrs=m&"))
        assertFalse(gPlain.contains("traffic"))

        val gTraffic = com.example.northstar.dash.map.TileSource.GOOGLE.url(15, 23444, 15226, liveTraffic = true)
        assertTrue(gTraffic.contains("lyrs=m,traffic&"))

        val ttLight = com.example.northstar.dash.map.TileSource.TOMTOM_NIGHT.url(
            16, 46888, 30452, apiKey = "tt_test_key", darkMode = false,
        )
        assertTrue(ttLight.contains("/map/1/tile/basic/main/16/46888/30452.png"))
        assertTrue(ttLight.contains("view=IN"))
        assertEquals(
            "tiles_tomtom_light_v1",
            com.example.northstar.dash.map.TileSource.TOMTOM_NIGHT.cacheNamespaceFor(liveTraffic = true, darkMode = false),
        )

        val ttNight = com.example.northstar.dash.map.TileSource.TOMTOM_NIGHT.url(
            16, 46888, 30452, apiKey = "tt_test_key", darkMode = true,
        )
        assertTrue(ttNight.contains("/map/1/tile/basic/night/16/46888/30452.png"))
        assertEquals(
            "tiles_tomtom_night_v1",
            com.example.northstar.dash.map.TileSource.TOMTOM_NIGHT.cacheNamespaceFor(liveTraffic = true, darkMode = true),
        )

        val ttFlowLight = com.example.northstar.dash.map.TileSource.tomtomTrafficFlowUrl(
            16, 46888, 30452, "tt_test_key", darkMode = false,
        )
        assertTrue(ttFlowLight.contains("/traffic/map/4/tile/flow/relative0/16/46888/30452.png"))

        val ttFlowDark = com.example.northstar.dash.map.TileSource.tomtomTrafficFlowUrl(
            16, 46888, 30452, "tt_test_key", darkMode = true,
        )
        // Always uses vivid relative0 so yellow/orange traffic lines never dim into olive-brown in dark mode
        assertTrue(ttFlowDark.contains("/traffic/map/4/tile/flow/relative0/16/46888/30452.png"))

        // At XYZ z=1, 2x2 block (0,0) covers the whole 512x512 world centred at (0,0) with MapLibre zoom z-1 = 0
        val olaLightBlock = com.example.northstar.dash.map.TileSource.OLA_MAPS.blockUrl(
            1, 0, 0, "ola_test_key", darkMode = false,
        )!!
        assertEquals(
            "https://api.olamaps.io/tiles/v1/styles/default-light-standard/static/0.000000,0.000000,0/512x512.png?api_key=ola_test_key",
            olaLightBlock,
        )
        assertEquals(
            "tiles_ola_light_v1",
            com.example.northstar.dash.map.TileSource.OLA_MAPS.cacheNamespaceFor(liveTraffic = true, darkMode = false),
        )

        val olaDarkBlock = com.example.northstar.dash.map.TileSource.OLA_MAPS.blockUrl(
            1, 0, 0, "ola_test_key", darkMode = true,
        )!!
        assertEquals(
            "https://api.olamaps.io/tiles/v1/styles/default-dark-standard/static/0.000000,0.000000,0/512x512.png?api_key=ola_test_key",
            olaDarkBlock,
        )
        assertEquals(
            "tiles_ola_dark_v1",
            com.example.northstar.dash.map.TileSource.OLA_MAPS.cacheNamespaceFor(liveTraffic = true, darkMode = true),
        )

        // Auto day/night window: Light 06:00..18:29, Dark 18:30..05:59
        assertFalse(com.example.northstar.data.MapPrefs.isNightHour(14, 0))
        assertFalse(com.example.northstar.data.MapPrefs.isNightHour(18, 29))
        assertTrue(com.example.northstar.data.MapPrefs.isNightHour(18, 30))
        assertTrue(com.example.northstar.data.MapPrefs.isNightHour(5, 59))
        assertFalse(com.example.northstar.data.MapPrefs.isNightHour(6, 0))
    }

    @Test
    fun olaRouter_parsesTrafficRoutesAndDetectsIndianFlyovers() {
        // Simple 2-point polyline (_p~iF~ps|U_ulLnnqC = (38.5, -120.2) -> (40.7, -120.95))
        val r = com.example.northstar.dash.nav.OlaRouter.buildRouteFromParsed(
            encodedPolyline = "_p~iF~ps|U_ulLnnqC",
            totalDistMeters = 4200.0,
            totalDurationSec = 540.0,
            summary = "Outer Ring Road",
            steps = listOf(
                com.example.northstar.dash.nav.OlaRouter.RawStep(
                    instruction = "Take the <b>Silk Board Flyover</b>",
                    maneuver = "keep-right",
                    location = GeoPoint(38.5, -120.2),
                ),
                com.example.northstar.dash.nav.OlaRouter.RawStep(
                    instruction = "Turn left onto Hosur Road",
                    maneuver = "turn-left",
                    location = GeoPoint(40.7, -120.95),
                ),
            ),
            travelAdvisory = "0,1,10",
        )!!

        assertEquals(4200.0, r.totalMeters, 0.1)
        assertEquals(540.0, r.totalSeconds, 0.1)
        assertEquals("Ola", r.trafficEngine)
        assertEquals(1, r.trafficSpans.size)
        assertEquals(com.example.northstar.dash.nav.CongestionLevel.HEAVY, r.trafficSpans[0].level)
        assertTrue(r.summary.startsWith("Outer Ring Road"))
        assertTrue(r.maneuvers.any { it.flyover && it.instruction == "Take the flyover" })
        assertTrue(r.maneuvers.any { it.type == ManeuverType.TURN_LEFT })
        assertEquals(
            ManeuverType.ROUNDABOUT,
            com.example.northstar.dash.nav.OlaRouter.mapManeuver("roundabout-left", "At the roundabout"),
        )
    }

    @Test
    fun realTimeRouteTraffic_parsesOlaTravelAdvisoryTomTomSectionsAndLiveMidRideProjection() {
        // Ola travel_advisory: 0=NORMAL (omitted), 5=MODERATE (yellow), 10=HEAVY (red), 15=SEVERE (maroon)
        val spans = com.example.northstar.dash.nav.OlaRouter.parseTravelAdvisory(
            "0,4,0|4,7,5|7,9,5|9,14,10|14,18,0|18,20,15",
            pointCount = 21,
        )
        assertEquals(3, spans.size)
        assertEquals(
            com.example.northstar.dash.nav.TrafficSpan(4, 9, com.example.northstar.dash.nav.CongestionLevel.MODERATE),
            spans[0],
        )
        assertEquals(
            com.example.northstar.dash.nav.TrafficSpan(9, 14, com.example.northstar.dash.nav.CongestionLevel.HEAVY),
            spans[1],
        )
        assertEquals(
            com.example.northstar.dash.nav.TrafficSpan(18, 20, com.example.northstar.dash.nav.CongestionLevel.SEVERE),
            spans[2],
        )

        // TomTom section classification
        assertEquals(
            com.example.northstar.dash.nav.CongestionLevel.MODERATE,
            com.example.northstar.dash.nav.TomTomRouter.classifyTomTomSection("JAM", 1, 22),
        )
        assertEquals(
            com.example.northstar.dash.nav.CongestionLevel.HEAVY,
            com.example.northstar.dash.nav.TomTomRouter.classifyTomTomSection("JAM", 2, 9),
        )
        assertEquals(
            com.example.northstar.dash.nav.CongestionLevel.SEVERE,
            com.example.northstar.dash.nav.TomTomRouter.classifyTomTomSection("ROAD_CLOSURE", 4, 0),
        )

        // Mid-ride live traffic projection updates yellow/red jams ahead without altering route geometry
        val pts = (0..10).map { i -> GeoPoint(12.9200, 77.6200 + i * 0.0010) }
        val cum = DoubleArray(pts.size) { i -> i * 108.0 }
        val freshFromIdx3 = Route(
            geometry = pts.subList(3, pts.size),
            maneuvers = emptyList(),
            totalMeters = 756.0,
            totalSeconds = 180.0,
            cumulative = DoubleArray(pts.size - 3) { i -> i * 108.0 },
            trafficSpans = listOf(
                com.example.northstar.dash.nav.TrafficSpan(1, 3, com.example.northstar.dash.nav.CongestionLevel.MODERATE), // pts 4..6
                com.example.northstar.dash.nav.TrafficSpan(4, 6, com.example.northstar.dash.nav.CongestionLevel.HEAVY),    // pts 7..9
            ),
            trafficEngine = "Ola",
        )
        val projected = Route.projectTrafficSpans(
            targetGeometry = pts,
            existingSpans = emptyList(),
            freshRoute = freshFromIdx3,
            fromIndex = 3,
        )
        assertEquals(
            listOf(
                com.example.northstar.dash.nav.TrafficSpan(4, 6, com.example.northstar.dash.nav.CongestionLevel.MODERATE),
                com.example.northstar.dash.nav.TrafficSpan(7, 9, com.example.northstar.dash.nav.CongestionLevel.HEAVY),
            ),
            projected,
        )
    }
}
