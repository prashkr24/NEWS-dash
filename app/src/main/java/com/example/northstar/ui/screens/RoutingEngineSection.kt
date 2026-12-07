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
import com.example.northstar.data.RoutePrefs
import com.example.northstar.ui.theme.*

/**
 * "Routing" settings section: TomTom (traffic-aware, default) vs OSRM (no setup).
 * Mirrors MapProviderSection's look. Applies to the next route calculation.
 */
@Composable
fun RoutingEngineSection() {
    val context = LocalContext.current
    var selected by remember { mutableStateOf(RoutePrefs.engine(context)) }
    var olaKey by remember { mutableStateOf(com.example.northstar.data.MapPrefs.olaKey(context) ?: "") }
    var keyDialogEngine by remember { mutableStateOf<String?>(null) }

    DisposableEffect(context) {
        val l = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            selected = RoutePrefs.engine(context)
            olaKey = com.example.northstar.data.MapPrefs.olaKey(context) ?: ""
        }
        RoutePrefs.raw(context).registerOnSharedPreferenceChangeListener(l)
        com.example.northstar.data.MapPrefs.raw(context).registerOnSharedPreferenceChangeListener(l)
        onDispose {
            RoutePrefs.raw(context).unregisterOnSharedPreferenceChangeListener(l)
            com.example.northstar.data.MapPrefs.raw(context).unregisterOnSharedPreferenceChangeListener(l)
        }
    }

    data class EngineOpt(val id: String, val title: String, val sub: String)
    val options = listOf(
        EngineOpt(
            RoutePrefs.ENGINE_TOMTOM, "TomTom · Live Traffic",
            "Motorcycle traffic-aware ETAs & alternatives · free key (2,500/day)",
        ),
        EngineOpt(
            RoutePrefs.ENGINE_OLA, "Ola Maps · India Traffic",
            if (olaKey.isBlank()) "India-first traffic routing · tap to add free Ola Maps key"
            else "India-first traffic routing · 500k free calls/month",
        ),
        EngineOpt(
            RoutePrefs.ENGINE_OSRM, "OSRM",
            "Free, no setup · no traffic data (free-flow times)",
        ),
    )

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Surf1)
            .border(1.dp, Line, RoundedCornerShape(14.dp))
            .padding(12.dp),
    ) {
        options.forEach { opt ->
            val active = opt.id == selected
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (active) Surf2 else Surf1)
                    .border(1.dp, if (active) Brava else Line, RoundedCornerShape(10.dp))
                    .clickable {
                        selected = opt.id
                        RoutePrefs.setEngine(context, opt.id)
                        if (opt.id == RoutePrefs.ENGINE_OLA && com.example.northstar.data.MapPrefs.olaKey(context) == null) {
                            keyDialogEngine = RoutePrefs.ENGINE_OLA
                        }
                    }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(opt.title, color = TextHi, fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold, fontFamily = GeistFamily)
                    Text(opt.sub, color = TextLo, fontSize = 11.5.sp,
                        modifier = Modifier.padding(top = 2.dp))
                }
                if (active) Text("ACTIVE", color = BravaBright, fontSize = 10.sp,
                    fontWeight = FontWeight.Bold, fontFamily = GeistMonoFamily)
            }
            Spacer(Modifier.height(8.dp))
        }

        if (selected == RoutePrefs.ENGINE_TOMTOM) {
            Text(
                "Change TomTom key",
                color = BravaBright, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { keyDialogEngine = RoutePrefs.ENGINE_TOMTOM }
                    .padding(horizontal = 6.dp, vertical = 6.dp),
            )
        } else if (selected == RoutePrefs.ENGINE_OLA) {
            Text(
                if (olaKey.isBlank()) "Add Ola Maps API key (required for Ola routing)"
                else "Change Ola Maps API key (shared with Dash map)",
                color = BravaBright, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { keyDialogEngine = RoutePrefs.ENGINE_OLA }
                    .padding(horizontal = 6.dp, vertical = 6.dp),
            )
        }
    }

    keyDialogEngine?.let { eng ->
        val isOla = eng == RoutePrefs.ENGINE_OLA
        var draft by remember(eng) {
            mutableStateOf(
                if (isOla) (com.example.northstar.data.MapPrefs.olaKey(context) ?: "")
                else (RoutePrefs.tomtomKey(context) ?: "")
            )
        }
        AlertDialog(
            onDismissRequest = { keyDialogEngine = null },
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
                            "Free key from maps.olakrutrim.com (500,000 calls/month). Shared with Ola Maps on the Dash."
                        else
                            "Free key from developer.tomtom.com (no card). Stays on this phone.",
                        color = TextMid, fontSize = 12.5.sp,
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = draft, onValueChange = { draft = it },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (isOla) {
                        com.example.northstar.data.MapPrefs.setOlaKey(context, draft)
                        olaKey = draft.trim()
                    } else {
                        RoutePrefs.setTomtomKey(context, draft)
                    }
                    keyDialogEngine = null
                }) { Text("Save", color = BravaBright) }
            },
            dismissButton = {
                TextButton(onClick = { keyDialogEngine = null }) { Text("Cancel", color = TextLo) }
            },
        )
    }
}
