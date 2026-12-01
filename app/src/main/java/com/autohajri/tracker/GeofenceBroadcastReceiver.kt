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

        if (event.geofenceTransition == Geofence.GEOFENCE_TRANSITION_ENTER) {
            val store = AttendanceStore(context)
            val today = store.todayStr()
            val added = store.markAttendance(today, "PRESENT", "Auto GPS", overwrite = false)
            if (added) {
                NotificationHelper.show(
                    context,
                    "Auto Hajri: Present Marked",
                    "Aap duty location par pahunch gaye hain (${store.nowTimeStr()})."
                )
            }
        }
    }
}
