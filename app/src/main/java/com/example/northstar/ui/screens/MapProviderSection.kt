package com.example.northstar.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.northstar.data.MapPrefs
import com.example.northstar.dash.map.TileSource
import com.example.northstar.ui.theme.*

/**
 * "Dash map" settings section: pick Google Maps or Mappls tiles, and enter the Mappls
 * REST key when Mappls is selected. Insert into SettingsScreen's Column:
 *
 *     SectionLabel("DASH MAP")
 *     MapProviderSection(onSourceChanged = { vm.onTileSourceChanged(it) })
 *
 * Styling mirrors the existing SettingRow/SectionLabel look (Surf2/Line/Gold tokens).
 */
@Composable
fun MapProviderSection(onSourceChanged: (TileSource) -> Unit = {}) {
    val context = LocalContext.current
    var selected by remember { mutableStateOf(MapPrefs.tileSource(context)) }
    var themeMode by remember { mutableStateOf(MapPrefs.themeMode(context)) }
    var liveTraffic by remember { mutableStateOf(MapPrefs.liveTraffic(context)) }
    var olaKey by remember { mutableStateOf(MapPrefs.olaKey(context) ?: "") }
    var tomtomKey by remember { mutableStateOf(com.example.northstar.data.RoutePrefs.tomtomKey(context) ?: "") }
    var keyDialogTarget by remember { mutableStateOf<TileSource?>(null) }

    DisposableEffect(context) {
        val l = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            selected = MapPrefs.tileSource(context)
            themeMode = MapPrefs.themeMode(context)
            liveTraffic = MapPrefs.liveTraffic(context)
            olaKey = MapPrefs.olaKey(context) ?: ""
            tomtomKey = com.example.northstar.data.RoutePrefs.tomtomKey(context) ?: ""
        }
        MapPrefs.raw(context).registerOnSharedPreferenceChangeListener(l)
        com.example.northstar.data.RoutePrefs.raw(context).registerOnSharedPreferenceChangeListener(l)
        onDispose {
            MapPrefs.raw(context).unregisterOnSharedPreferenceChangeListener(l)
            com.example.northstar.data.RoutePrefs.raw(context).unregisterOnSharedPreferenceChangeListener(l)
        }
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Surf1)
            .border(1.dp, Line, RoundedCornerShape(14.dp))
            .padding(12.dp)
    ) {
        // Light / Dark / Auto theme selector (applies across Ola Maps, TomTom, Google, and 3D)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(Surf2)
                .border(1.dp, Line, RoundedCornerShape(10.dp))
                .padding(horizontal = 14.dp, vertical = 11.dp),
        ) {
            Text(
                "Map Theme",
                color = TextHi, fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold, fontFamily = GeistFamily,
            )
            Text(
                when (themeMode) {
                    com.example.northstar.data.MapThemeMode.LIGHT ->
                        "Light · high-contrast daytime roads on Dash"
                    com.example.northstar.data.MapThemeMode.DARK ->
                        "Dark · low-glare night map on Dash"
                    com.example.northstar.data.MapThemeMode.AUTO ->
                        "Auto · Light 6:00 AM – 6:30 PM, Dark at night"
                },
                color = TextLo, fontSize = 11.5.sp, modifier = Modifier.padding(top = 2.dp, bottom = 9.dp),
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(9.dp))
                    .background(Surf1)
                    .border(1.dp, Line, RoundedCornerShape(9.dp))
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                com.example.northstar.data.MapThemeMode.entries.forEach { mode ->
                    val active = mode == themeMode
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(7.dp))
                            .background(if (active) Gold else Surf1)
                            .clickable {
                                themeMode = mode
                                MapPrefs.setThemeMode(context, mode)
                            }
                            .padding(vertical = 8.dp),
                    ) {
                        Text(
                            mode.label,
                            color = if (active) Bg0 else TextMid,
                            fontSize = 12.5.sp,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                            fontFamily = GeistFamily,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        // Real-time traffic switch (applies to Google, TomTom, and Ola Maps)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(Surf2)
                .border(1.dp, Line, RoundedCornerShape(10.dp))
                .clickable {
                    val next = !liveTraffic
                    liveTraffic = next
                    MapPrefs.setLiveTraffic(context, next)
                }
                .padding(horizontal = 14.dp, vertical = 11.dp),
        ) {
            Column(Modifier.weight(1f).padding(end = 10.dp)) {
                Text(
                    "Live Traffic on Dash",
                    color = TextHi, fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold, fontFamily = GeistFamily,
                )
                Text(
                    if (liveTraffic) "On · real-time congestion lines refresh every 2 min"
                    else "Off · road map only (lowest mobile data usage)",
                    color = TextLo, fontSize = 11.5.sp, modifier = Modifier.padding(top = 2.dp),
                )
            }
            com.example.northstar.ui.components.NorthstarToggle(liveTraffic) { next ->
                liveTraffic = next
                MapPrefs.setLiveTraffic(context, next)
            }
        }

        Spacer(Modifier.height(10.dp))

        TileSource.entries.filter { it != TileSource.MAPPLS }.forEach { src ->
            val active = src == selected
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (active) Surf2 else Surf1)
                    .border(1.dp, if (active) Gold else Line, RoundedCornerShape(10.dp))
                    .clickable {
                        selected = src
                        MapPrefs.setTileSource(context, src)
                        if (src.requiresApiKey && MapPrefs.apiKeyFor(context, src) == null) {
                            keyDialogTarget = src
                        } else {
                            if (src == TileSource.OLA_MAPS) {
                                com.example.northstar.data.RoutePrefs.setEngine(
                                    context, com.example.northstar.data.RoutePrefs.ENGINE_OLA
                                )
                            }
                            onSourceChanged(MapPrefs.effectiveTileSource(context))
                        }
                    }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(src.displayName, color = TextHi, fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold, fontFamily = GeistFamily)
                    Text(
                        when (src) {
                            TileSource.GOOGLE ->
                                "Best India POI & live traffic detail · no key needed"
                            TileSource.TOMTOM_NIGHT ->
                                "Light & dark maps + live traffic flow · 50k free tiles/day"
                            TileSource.OLA_MAPS -> if (olaKey.isBlank())
                                "India-first light & dark maps + Ola route traffic · tap to add key"
                            else
                                "India-first light & dark maps + Ola route traffic · 500k free/month"
                            TileSource.MAPPLS ->
                                "Indian road data · Beta"
                            TileSource.MAPLIBRE_3D ->
                                "Raised 3D buildings · Experimental · OSM data, no key"
                        },
                        color = TextLo, fontSize = 11.5.sp, modifier = Modifier.padding(top = 2.dp),
                    )
                }
                if (active) Text("ACTIVE", color = Gold, fontSize = 10.sp,
                    fontWeight = FontWeight.Bold, fontFamily = GeistMonoFamily)
            }
            Spacer(Modifier.height(8.dp))
        }

        if (selected == TileSource.OLA_MAPS) {
            Text(
                if (olaKey.isBlank()) "No Ola Maps key yet — showing Google Maps until you add one (tap here)."
                else "Change Ola Maps API key",
                color = Gold, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { keyDialogTarget = TileSource.OLA_MAPS }
                    .padding(horizontal = 6.dp, vertical = 6.dp),
            )
        } else if (selected == TileSource.TOMTOM_NIGHT) {
            Text(
                if (tomtomKey.isBlank()) "Add TomTom API key"
                else "Change TomTom API key (shared with Routing)",
                color = Gold, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { keyDialogTarget = TileSource.TOMTOM_NIGHT }
                    .padding(horizontal = 6.dp, vertical = 6.dp),
            )
        }
    }

    keyDialogTarget?.let { target ->
        val isOla = target == TileSource.OLA_MAPS
        var draft by remember(target) {
            mutableStateOf(if (isOla) olaKey else tomtomKey)
        }
        AlertDialog(
            onDismissRequest = { keyDialogTarget = null },
            containerColor = Surf1,
            title = {
                Text(
                    if (isOla) "Ola Maps API key" else "TomTom API key",
                    color = TextHi, fontSize = 16.sp, fontFamily = GeistFamily,
                )
            },
            text = {
                Column {
                    Text(
                        if (isOla)
                            "Create a free key (500,000 calls/month) at maps.olakrutrim.com → Console → Project → API Key, then paste it here. Also unlocks Ola Maps routing."
                        else
                            "Free key from developer.tomtom.com (50,000 tiles/day + 2,500 routes/day, no card). Stays on this phone.",
                        color = TextMid, fontSize = 12.5.sp,
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = draft, onValueChange = { draft = it },
                        singleLine = true,
                        placeholder = { Text("Paste API key", color = TextLo) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (isOla) {
                        MapPrefs.setOlaKey(context, draft)
                        olaKey = draft.trim()
                        if (olaKey.isNotBlank()) {
                            com.example.northstar.data.RoutePrefs.setEngine(
                                context, com.example.northstar.data.RoutePrefs.ENGINE_OLA
                            )
                        }
                    } else {
                        com.example.northstar.data.RoutePrefs.setTomtomKey(context, draft)
                        tomtomKey = draft.trim()
                    }
                    keyDialogTarget = null
                    onSourceChanged(MapPrefs.effectiveTileSource(context))
                }) { Text("Save", color = Gold) }
            },
            dismissButton = {
                TextButton(onClick = { keyDialogTarget = null }) { Text("Cancel", color = TextLo) }
            },
        )
    }
}
