package com.example.northstar.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.northstar.data.MapPrefs
import com.example.northstar.dash.map.TileSource
import com.example.northstar.ui.theme.*

/**
 * Compact two-segment dash-map switch (Google | Mappls) for placing inline on the Route
 * screen, right above Start navigation. Writes the same MapPrefs the Settings screen and
 * TileProvider use, so the choice is shared everywhere and applies on the next dash frame.
 */
@Composable
fun MapProviderQuickToggle(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var selected by remember { mutableStateOf(MapPrefs.tileSource(context)) }
    var themeMode by remember { mutableStateOf(MapPrefs.themeMode(context)) }
    var liveTraffic by remember { mutableStateOf(MapPrefs.liveTraffic(context)) }
    var showOlaKeyDialog by remember { mutableStateOf(false) }

    DisposableEffect(context) {
        val l = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            selected = MapPrefs.tileSource(context)
            themeMode = MapPrefs.themeMode(context)
            liveTraffic = MapPrefs.liveTraffic(context)
        }
        MapPrefs.raw(context).registerOnSharedPreferenceChangeListener(l)
        onDispose { MapPrefs.raw(context).unregisterOnSharedPreferenceChangeListener(l) }
    }

    Column(modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 2.dp, bottom = 6.dp),
        ) {
            Text(
                "DASH MAP",
                color = TextLo, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                fontFamily = GeistMonoFamily, modifier = Modifier.weight(1f),
            )
            Text(
                text = when (themeMode) {
                    com.example.northstar.data.MapThemeMode.LIGHT -> "☀ LIGHT"
                    com.example.northstar.data.MapThemeMode.DARK  -> "☾ DARK"
                    com.example.northstar.data.MapThemeMode.AUTO  -> "◐ AUTO"
                },
                color = Gold,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = GeistMonoFamily,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable {
                        val modes = com.example.northstar.data.MapThemeMode.entries
                        val next = modes[(modes.indexOf(themeMode) + 1) % modes.size]
                        themeMode = next
                        MapPrefs.setThemeMode(context, next)
                    }
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = if (liveTraffic) "● TRAFFIC ON" else "○ TRAFFIC OFF",
                color = if (liveTraffic) Gold else TextLo,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = GeistMonoFamily,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable {
                        val next = !liveTraffic
                        liveTraffic = next
                        MapPrefs.setLiveTraffic(context, next)
                    }
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Surf1)
                .border(1.dp, Line, RoundedCornerShape(12.dp))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            TileSource.entries.filter { it != TileSource.MAPPLS }.forEach { src ->
                val active = src == selected
                Text(
                    text = src.shortLabel,
                    color = if (active) Bg0 else TextMid,
                    fontSize = 12.5.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    fontFamily = GeistFamily,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (active) Gold else Surf1)
                        .clickable {
                            selected = src
                            MapPrefs.setTileSource(context, src)
                            if (src == TileSource.OLA_MAPS) {
                                if (MapPrefs.olaKey(context) == null) {
                                    showOlaKeyDialog = true
                                } else {
                                    com.example.northstar.data.RoutePrefs.setEngine(
                                        context, com.example.northstar.data.RoutePrefs.ENGINE_OLA
                                    )
                                }
                            }
                        }
                        .padding(vertical = 10.dp),
                )
            }
        }
    }

    if (showOlaKeyDialog) {
        var draft by remember { mutableStateOf(MapPrefs.olaKey(context) ?: "") }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showOlaKeyDialog = false },
            containerColor = Surf1,
            title = { Text("Ola Maps API key", color = TextHi, fontSize = 16.sp, fontFamily = GeistFamily) },
            text = {
                Column {
                    Text(
                        "Get a free API key (500,000 calls/month) at maps.olakrutrim.com → Console → Project → API Key, then paste it here.",
                        color = TextMid, fontSize = 12.5.sp,
                    )
                    Spacer(Modifier.height(10.dp))
                    androidx.compose.material3.OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        singleLine = true,
                        placeholder = { Text("Paste Ola Maps API key", color = TextLo) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    MapPrefs.setOlaKey(context, draft)
                    if (draft.trim().isNotBlank()) {
                        com.example.northstar.data.RoutePrefs.setEngine(
                            context, com.example.northstar.data.RoutePrefs.ENGINE_OLA
                        )
                    }
                    showOlaKeyDialog = false
                }) { Text("Save", color = Gold) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { showOlaKeyDialog = false }) {
                    Text("Cancel", color = TextLo)
                }
            },
        )
    }
}
