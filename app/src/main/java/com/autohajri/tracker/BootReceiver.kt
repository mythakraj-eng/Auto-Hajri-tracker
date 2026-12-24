package com.autohajri.tracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED -> {
                val app = context.applicationContext
                if (BuildConfig.IS_MASTER_APP) return
                AutoAbsentWorker.schedule(app)
                GuardianWorker.schedule(app)
                SyncFlushWorker.schedule(app)
                ShiftBoundaryAlarmReceiver.scheduleNextBoundaryPulse(app)
                if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
                    app.getSharedPreferences("auto_hajri_pro_prefs", Context.MODE_PRIVATE)
                        .edit().putBoolean("geofence_registered", false).apply()
                }
                val cfg = AttendanceStore(app).getConfig()
                if (cfg.isSet && GeofenceHelper.hasRequiredLocationPermissions(app)) {
                    GeofenceHelper.registerDutyGeofence(
                        app,
                        cfg.lat,
                        cfg.lng,
                        cfg.radiusMeters,
                        cfg.dwellMinutes
                    )
                    MachineSelfieDwellReceiver.registerOneHourCompanyDwell(app, AttendanceStore(app))
                }
            }
        }
    }
}
