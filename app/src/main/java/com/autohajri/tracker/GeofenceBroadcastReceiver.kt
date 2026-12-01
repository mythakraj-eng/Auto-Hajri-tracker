package com.autohajri.tracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent

class GeofenceBroadcastReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val event = GeofencingEvent.fromIntent(intent) ?: return
        if (event.hasError()) return

        val store = AttendanceStore(context)
        val cfg = store.getConfig()

        when (event.geofenceTransition) {
            Geofence.GEOFENCE_TRANSITION_ENTER -> {
                // Record entry timestamp for dual-layer anti-false hajri verification
                val loc = event.triggeringLocation
                if (loc != null && cfg.isSet) {
                    val dist = store.calculateDistanceMeters(loc.latitude, loc.longitude, cfg.lat, cfg.lng)
                    store.saveLastRadarCheck(dist, dist <= cfg.radiusMeters)
                }
            }
            Geofence.GEOFENCE_TRANSITION_EXIT -> {
                val loc = event.triggeringLocation
                if (loc != null && cfg.isSet) {
                    val dist = store.calculateDistanceMeters(loc.latitude, loc.longitude, cfg.lat, cfg.lng)
                    store.saveLastRadarCheck(dist, false)
                }
            }
            Geofence.GEOFENCE_TRANSITION_DWELL -> {
                // Triggered only after worker stays inside the duty zone for >= dwellMinutes
                val loc = event.triggeringLocation
                if (loc != null && cfg.isSet) {
                    // Reject severely inaccurate cell-tower jumps (> 120m inaccuracy)
                    if (loc.hasAccuracy() && loc.accuracy > 120f) return
                    val dist = store.calculateDistanceMeters(loc.latitude, loc.longitude, cfg.lat, cfg.lng)
                    store.saveLastRadarCheck(dist, true)
                }
                val (marked, msg) = store.recordAutoArrival(sourceTag = "Geofence Dwell ${cfg.dwellMinutes}m")
                if (marked) {
                    NotificationHelper.show(
                        context,
                        "Auto Hajri Marked",
                        msg,
                        id = 1001
                    )
                }
            }
        }
    }
}
