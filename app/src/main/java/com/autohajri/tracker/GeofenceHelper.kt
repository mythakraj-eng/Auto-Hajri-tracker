package com.autohajri.tracker

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices

/**
 * Upgrade 1: Concentric Dual Geofence (Core 150m + Outer Buffer 280m).
 */
object GeofenceHelper {
    private const val LEGACY_GEOFENCE_ID = "DUTY_ZONE_PRO"
    private const val ACTIVE_GEOFENCE_PREF = "active_geofence_id"
    private const val ACTIVE_OUTER_GEOFENCE_PREF = "active_outer_geofence_id"

    fun hasRequiredLocationPermissions(context: Context): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!fine) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun getPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, GeofenceBroadcastReceiver::class.java)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getBroadcast(context, 0, intent, flags)
    }

    @SuppressLint("MissingPermission")
    fun registerDutyGeofence(
        context: Context,
        lat: Double,
        lng: Double,
        radiusMeters: Float,
        dwellMinutes: Int,
        persistNewWorkLocation: Boolean = false,
        onResult: ((Boolean) -> Unit)? = null
    ) {
        val fineGranted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val backgroundGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        if (!fineGranted || !backgroundGranted ||
            !lat.isFinite() || lat !in -90.0..90.0 ||
            !lng.isFinite() || lng !in -180.0..180.0 ||
            !radiusMeters.isFinite() || radiusMeters !in 50f..1000f) {
            onResult?.invoke(false)
            return
        }

        val client = LocationServices.getGeofencingClient(context)
        val loiterMs = (dwellMinutes.coerceAtLeast(1) * 60 * 1000)
        val hashHex = String.format(java.util.Locale.US, "%.5f_%.5f", lat, lng).hashCode().toUInt().toString(16)
        val coreGeofenceId = "DUTY_CORE_$hashHex"
        val outerGeofenceId = "DUTY_OUTER_$hashHex"
        val outerRadius = (radiusMeters * 1.85f).coerceIn(radiusMeters + 80f, 500f)

        val coreGeofence = Geofence.Builder()
            .setRequestId(coreGeofenceId)
            .setCircularRegion(lat, lng, radiusMeters)
            .setExpirationDuration(Geofence.NEVER_EXPIRE)
            .setNotificationResponsiveness(45_000)
            .setLoiteringDelay(loiterMs)
            .setTransitionTypes(
                Geofence.GEOFENCE_TRANSITION_ENTER or
                    Geofence.GEOFENCE_TRANSITION_DWELL or
                    Geofence.GEOFENCE_TRANSITION_EXIT
            )
            .build()

        val outerBufferGeofence = Geofence.Builder()
            .setRequestId(outerGeofenceId)
            .setCircularRegion(lat, lng, outerRadius)
            .setExpirationDuration(Geofence.NEVER_EXPIRE)
            .setNotificationResponsiveness(60_000)
            .setLoiteringDelay(loiterMs)
            .setTransitionTypes(
                Geofence.GEOFENCE_TRANSITION_ENTER or
                    Geofence.GEOFENCE_TRANSITION_DWELL or
                    Geofence.GEOFENCE_TRANSITION_EXIT
            )
            .build()

        val request = GeofencingRequest.Builder()
            .setInitialTrigger(
                GeofencingRequest.INITIAL_TRIGGER_ENTER or
                    GeofencingRequest.INITIAL_TRIGGER_DWELL
            )
            .addGeofence(coreGeofence)
            .addGeofence(outerBufferGeofence)
            .build()

        val pi = getPendingIntent(context)
        client.addGeofences(request, pi)
            .addOnSuccessListener {
                val prefs = context.applicationContext.getSharedPreferences(
                    "auto_hajri_pro_prefs", Context.MODE_PRIVATE
                )
                val oldCoreId = prefs.getString(ACTIVE_GEOFENCE_PREF, LEGACY_GEOFENCE_ID)
                val oldOuterId = prefs.getString(ACTIVE_OUTER_GEOFENCE_PREF, "")
                val editor = prefs.edit()
                    .putString(ACTIVE_GEOFENCE_PREF, coreGeofenceId)
                    .putString(ACTIVE_OUTER_GEOFENCE_PREF, outerGeofenceId)
                    .putBoolean("geofence_registered", true)
                    .putLong("geofence_registered_epoch", System.currentTimeMillis())
                if (persistNewWorkLocation) {
                    editor.putBoolean("duty_set", true)
                        .putString("duty_lat", lat.toString())
                        .putString("duty_lng", lng.toString())
                        .putFloat("duty_radius", radiusMeters)
                        .putLong("duty_set_epoch", System.currentTimeMillis())
                }
                val saved = editor.commit()
                if (!saved) {
                    if (oldCoreId != coreGeofenceId) {
                        client.removeGeofences(listOf(coreGeofenceId, outerGeofenceId))
                    }
                    onResult?.invoke(false)
                } else {
                    if (persistNewWorkLocation) {
                        WifiAnchorHelper.learnCurrentWifiAnchor(context, clearExisting = true)
                    }
                    val toRemove = mutableListOf<String>()
                    if (!oldCoreId.isNullOrBlank() && oldCoreId != coreGeofenceId) toRemove.add(oldCoreId)
                    if (!oldOuterId.isNullOrBlank() && oldOuterId != outerGeofenceId) toRemove.add(oldOuterId)
                    if (toRemove.isNotEmpty()) client.removeGeofences(toRemove)
                    ShiftBoundaryAlarmReceiver.scheduleNextBoundaryPulse(context)
                    onResult?.invoke(true)
                }
            }
            .addOnFailureListener { onResult?.invoke(false) }
    }
}
