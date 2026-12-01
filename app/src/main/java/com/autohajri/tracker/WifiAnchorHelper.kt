package com.autohajri.tracker

import android.content.Context
import android.net.wifi.WifiManager

/**
 * Upgrade 5: Zero-extra-permission Wi-Fi BSSID Indoor Anchor.
 * Inside deep metal factory sheds where GPS accuracy drops to 100m-220m, matching the plant's
 * Wi-Fi router BSSIDs confirms the worker is indoors on the plant floor.
 */
object WifiAnchorHelper {
    private const val PREF_NAME = "auto_hajri_pro_prefs"
    private const val KEY_BSSIDS = "duty_wifi_bssids"

    @Suppress("DEPRECATION")
    fun currentConnectedBssid(context: Context): String? {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val info = wm?.connectionInfo
            val bssid = info?.bssid?.lowercase()?.trim()
            if (!bssid.isNullOrBlank() && bssid != "02:00:00:00:00:00" && bssid != "00:00:00:00:00:00") {
                bssid
            } else null
        } catch (_: Exception) {
            null
        }
    }

    fun learnCurrentWifiAnchor(context: Context, clearExisting: Boolean = false) {
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val bssid = currentConnectedBssid(context)
        val existing = if (clearExisting) mutableSetOf()
        else (prefs.getStringSet(KEY_BSSIDS, emptySet())?.toMutableSet() ?: mutableSetOf())
        if (bssid != null) {
            existing.add(bssid)
        }
        prefs.edit().putStringSet(KEY_BSSIDS, existing).apply()
    }

    fun isConnectedToAnchoredWifi(context: Context): Boolean {
        val bssid = currentConnectedBssid(context) ?: return false
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getStringSet(KEY_BSSIDS, emptySet()) ?: emptySet()
        return saved.contains(bssid)
    }
}
