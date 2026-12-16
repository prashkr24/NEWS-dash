package com.example.northstar.dash

import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.CompanionDeviceManager
import android.companion.WifiDeviceFilter
import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import java.util.regex.Pattern

/**
 * Wi-Fi-only [CompanionDeviceManager] association helper.
 *
 * Uses [WifiDeviceFilter] (zero Bluetooth required) so Android 17's `ActiveServices` grants
 * WayDash legitimate `REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND` eligibility
 * when auto-connecting to the Tripper Dash in the background.
 *
 * Note: Per AOSP `BluetoothDeviceFilterUtils.java`, `WifiDeviceFilter` evaluates its regex using
 * `Matcher.find()`, so we anchor the SSID with `\A...\z` to prevent substring matches.
 */
object DashWifiCompanionHelper {
    private const val TAG = "DashWifiCompanion"

    internal fun exactSsidPattern(ssid: String): Pattern =
        Pattern.compile("\\A" + Pattern.quote(ssid.trim()) + "\\z")

    fun isSupported(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            context.applicationContext.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)

    fun getAssociationCount(context: Context): Int {
        if (!isSupported(context)) return 0
        val cdm = context.applicationContext.getSystemService(Context.COMPANION_DEVICE_SERVICE)
            as? CompanionDeviceManager ?: return 0
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cdm.myAssociations.size
            } else {
                @Suppress("DEPRECATION")
                cdm.associations.size
            }
        }.getOrDefault(0)
    }

    fun isAssociated(context: Context): Boolean = getAssociationCount(context) > 0

    fun getAssociatedLabel(context: Context): String {
        if (!isSupported(context)) return ""
        val cdm = context.applicationContext.getSystemService(Context.COMPANION_DEVICE_SERVICE)
            as? CompanionDeviceManager ?: return ""
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val info = cdm.myAssociations.firstOrNull() ?: return ""
                info.displayName?.toString()?.takeIf { it.isNotBlank() }
                    ?: info.deviceMacAddress?.toString()?.uppercase().orEmpty()
            } else {
                @Suppress("DEPRECATION")
                cdm.associations.firstOrNull()?.uppercase().orEmpty()
            }
        }.getOrDefault("")
    }

    /** Removes all CompanionDeviceManager associations owned by WayDash (used during pairing reset). */
    fun disassociateAll(context: Context) {
        if (!isSupported(context)) return
        val cdm = context.applicationContext.getSystemService(Context.COMPANION_DEVICE_SERVICE)
            as? CompanionDeviceManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                for (assoc in cdm.myAssociations) {
                    runCatching { cdm.disassociate(assoc.id) }
                }
            } else {
                @Suppress("DEPRECATION")
                for (mac in cdm.associations) {
                    runCatching { cdm.disassociate(mac) }
                }
            }
            Log.i(TAG, "Cleared Wi-Fi CompanionDeviceManager associations")
        }.onFailure { e ->
            Log.w(TAG, "disassociateAll failed: ${e.message}")
        }
    }

    /**
     * Starts a one-time Wi-Fi-only CompanionDeviceManager association for [pairedSsid].
     * The Tripper Dash AP must be actively broadcasting so Android's companion discovery scan
     * finds it and displays the single-device confirmation sheet.
     */
    fun associateWifiDash(
        context: Context,
        pairedSsid: String,
        onIntentSender: (IntentSender) -> Unit,
        onAssociated: () -> Unit = {},
        onFailure: (String) -> Unit = {},
    ) {
        val cleanSsid = pairedSsid.trim()
        if (cleanSsid.isBlank()) {
            onFailure("Connect to your Tripper Dash once first so its RE_* SSID is known.")
            return
        }
        if (!isSupported(context)) {
            onFailure("Companion device setup is not supported on this device.")
            return
        }
        val cdm = context.applicationContext.getSystemService(Context.COMPANION_DEVICE_SERVICE)
            as? CompanionDeviceManager
        if (cdm == null) {
            onFailure("CompanionDeviceManager unavailable.")
            return
        }

        val filter = WifiDeviceFilter.Builder()
            .setNamePattern(exactSsidPattern(cleanSsid))
            .build()
        val request = AssociationRequest.Builder()
            .addDeviceFilter(filter)
            .setSingleDevice(true)
            .build()

        val cb = object : CompanionDeviceManager.Callback() {
            @Deprecated("Deprecated in Java")
            override fun onDeviceFound(chooserLauncher: IntentSender) {
                onIntentSender(chooserLauncher)
            }

            override fun onAssociationPending(intentSender: IntentSender) {
                onIntentSender(intentSender)
            }

            override fun onAssociationCreated(associationInfo: AssociationInfo) {
                Log.i(TAG, "Wi-Fi Companion association created: id=${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) associationInfo.id else -1}")
                onAssociated()
            }

            override fun onFailure(error: CharSequence?) {
                val msg = error?.toString().orEmpty().ifBlank { "No matching $cleanSsid hotspot found" }
                Log.w(TAG, "Wi-Fi Companion associate failed: $msg")
                onFailure(msg)
            }
        }

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cdm.associate(request, context.mainExecutor, cb)
            } else {
                @Suppress("DEPRECATION")
                cdm.associate(request, cb, null)
            }
        }.onFailure { e ->
            Log.w(TAG, "cdm.associate threw: ${e.message}")
            onFailure(e.message ?: "Companion association error")
        }
    }
}
