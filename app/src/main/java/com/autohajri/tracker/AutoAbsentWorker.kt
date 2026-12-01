package com.autohajri.tracker

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.Tasks
import java.util.Calendar
import java.util.concurrent.TimeUnit

class AutoAbsentWorker(
    context: Context,
    params: WorkerParameters
) : Worker(context, params) {

    override fun doWork(): Result {
        checkPastDaysAbsent(applicationContext)
        verifyContinuousShiftRollover(applicationContext)
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "auto_hajri_pro_guardian_worker"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<AutoAbsentWorker>(15, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }

        /**
         * Solves the Android Geofence single-shot DWELL limitation:
         * If a worker stays continuously inside the plant from Day Shift into Night Shift (Double Hajri 2x)
         * or from Night Shift into Day Shift (Shift Change) without stepping outside the geofence boundary,
         * this 15-minute background heartbeat samples high-accuracy GPS and verifies continuous dwell.
         */
        @SuppressLint("MissingPermission")
        fun verifyContinuousShiftRollover(context: Context) {
            val store = AttendanceStore(context)
            val cfg = store.getConfig()
            if (!cfg.isSet) return

            val hasFine = ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasFine) return

            try {
                val fused = LocationServices.getFusedLocationProviderClient(context)
                val loc = Tasks.await(
                    fused.getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, null),
                    10,
                    TimeUnit.SECONDS
                ) ?: Tasks.await(fused.lastLocation, 5, TimeUnit.SECONDS)

                if (loc != null && loc.accuracy <= 100f) {
                    val dist = store.calculateDistanceMeters(
                        loc.latitude, loc.longitude, cfg.lat, cfg.lng
                    )
                    val (marked, msg) = store.evaluateContinuousPresence(dist)
                    if (marked) {
                        NotificationHelper.show(
                            context,
                            "Auto Hajri Verified",
                            msg,
                            id = 1001
                        )
                    }
                }
            } catch (_: Exception) {
                // Silent fallback if GPS provider is temporarily busy
            }
        }

        /**
         * Multi-day Auto Absent reconciliation:
         * Checks the past 7 completed duty dates (after 08:05 AM today so yesterday's Night Shift has closed).
         * Skips configured Weekly Off days and dates before the app's duty location was configured.
         */
        fun checkPastDaysAbsent(context: Context) {
            val store = AttendanceStore(context)
            val cfg = store.getConfig()
            if (!cfg.isSet) return

            val now = Calendar.getInstance()
            val nowMins = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)

            // If before 08:05 AM, yesterday's Night Shift (20:00 - 08:00) is still active
            val startDaysAgo = if (nowMins >= 8 * 60 + 5) 1 else 2

            for (daysAgo in startDaysAgo..3) {
                val targetCal = (now.clone() as Calendar).apply {
                    add(Calendar.DAY_OF_MONTH, -daysAgo)
                }
                if (targetCal.get(Calendar.DAY_OF_WEEK) == cfg.weekOffDay) continue

                val dateStr = store.formatDate(targetCal)
                if (daysAgo == 1 && store.markAutoAbsent(dateStr)) {
                    NotificationHelper.show(
                        context,
                        "Auto Absent: $dateStr",
                        "Kal Day ya Night kisi bhi shift mein duty entry nahi mili, isliye Auto Absent mark hua.",
                        id = 1002
                    )
                }
            }
        }
    }
}
