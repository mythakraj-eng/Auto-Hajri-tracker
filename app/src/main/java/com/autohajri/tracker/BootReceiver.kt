package com.autohajri.tracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val cfg = AttendanceStore(context).getConfig()
            if (cfg.isSet) {
                GeofenceHelper.registerDutyGeofence(
                    context,
                    cfg.lat,
                    cfg.lng,
                    cfg.radiusMeters,
                    cfg.dwellMinutes
                )
            }
            AutoAbsentWorker.schedule(context)
        }
    }
}
