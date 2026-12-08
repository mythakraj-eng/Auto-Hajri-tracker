package com.autohajri.tracker

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import java.util.Locale

/**
 * Detects aggressive OEM battery-killing ROMs (Xiaomi/Vivo/Oppo/Realme) and provides
 * a one-tap whitelist helper for the 5-tap hidden menu without disturbing the default Worker UI.
 */
object OemBatteryHelper {

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun isAggressiveOem(): Boolean {
        val m = Build.MANUFACTURER.lowercase(Locale.US)
        return m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") ||
            m.contains("vivo") || m.contains("iqoo") || m.contains("oppo") ||
            m.contains("realme") || m.contains("oneplus")
    }

    fun oemAutostartHint(): String {
        val m = Build.MANUFACTURER.lowercase(Locale.US)
        return when {
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") ->
                "MIUI/HyperOS: Settings → Apps → Auto Hajri → Battery Saver = No Restrictions + Autostart ON"
            m.contains("vivo") || m.contains("iqoo") ->
                "Vivo/iQOO: iManager / Settings → Battery → High Background Power Consumption = Allow"
            m.contains("oppo") || m.contains("realme") || m.contains("oneplus") ->
                "ColorOS/RealmeUI: App Info → Battery Usage → Allow Background Activity + Auto-Launch ON"
            else ->
                "Battery: Settings → Apps → Auto Hajri → Battery = Unrestricted"
        }
    }

    fun buildBatteryWhitelistIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${context.packageName}")
            }
        } else {
            Intent(Settings.ACTION_SETTINGS)
        }
    }
}
