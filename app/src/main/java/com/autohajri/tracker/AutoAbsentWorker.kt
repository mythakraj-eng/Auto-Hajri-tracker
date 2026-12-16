package com.autohajri.tracker

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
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
        recordGuardianHeartbeat(applicationContext)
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

        @SuppressLint("MissingPermission")
        fun verifyContinuousShiftRollover(context: Context) {
            val store = AttendanceStore(context)
            val cfg = store.getConfig()
            if (!cfg.isSet) return

            val calendar = Calendar.getInstance()
            val minuteOfDay = calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
            val nearBoundary = minuteOfDay in (7 * 60)..(9 * 60 + 15) ||
                minuteOfDay in (19 * 60 + 10)..(21 * 60 + 15)
            if (!nearBoundary) return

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
                )

                val wifiMatched = WifiAnchorHelper.isConnectedToAnchoredWifi(context)
                val maxAcc = if (wifiMatched) 220f else 150f

                if (loc != null && loc.accuracy > 0f && loc.accuracy <= maxAcc &&
                    kotlin.math.abs(System.currentTimeMillis() - loc.time) <= 120_000L) {
                    val cfgNow = store.getConfig()
                    val rawDistance = store.calculateDistanceMeters(
                        loc.latitude, loc.longitude, cfgNow.lat, cfgNow.lng
                    )
                    val inside = ShiftPolicy.isInsideDutyZone(
                        rawDistance, loc.accuracy, cfgNow.radiusMeters, wifiMatched
                    )
                    GuardianEngine.recordValidLocationEvidence(context, loc.time, inside)
                    val (marked, msg) = store.evaluateContinuousPresence(loc)
                    if (marked) {
                        NotificationHelper.show(
                            context,
                            "Auto Hajri Verified",
                            msg,
                            id = 1001
                        )
                    } else if (inside) {
                        ActiveDwellVerificationWorker.scheduleAfterEnter(context, cfgNow.dwellMinutes)
                    }
                }
            } catch (_: Exception) {
            }
        }

        private const val HEALTH_PREFS = "auto_hajri_health"
        private const val LAST_GUARDIAN_RUN = "last_guardian_run_epoch"

        private fun recordGuardianHeartbeat(context: Context) {
            val prefs = context.getSharedPreferences(HEALTH_PREFS, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val previous = prefs.getLong(LAST_GUARDIAN_RUN, 0L)
            if (previous == 0L) {
                val today = Calendar.getInstance()
                val yesterday = (today.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, -1) }
                prefs.edit()
                    .putBoolean("incomplete_${AttendanceStore(context).formatDate(today)}", true)
                    .putBoolean("incomplete_${AttendanceStore(context).formatDate(yesterday)}", true)
                    .putLong(LAST_GUARDIAN_RUN, now).commit()
                return
            }
            if (now < previous) {
                val today = Calendar.getInstance()
                val yesterday = (today.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, -1) }
                prefs.edit()
                    .putBoolean("incomplete_${AttendanceStore(context).formatDate(today)}", true)
                    .putBoolean("incomplete_${AttendanceStore(context).formatDate(yesterday)}", true)
                    .putLong(LAST_GUARDIAN_RUN, now).commit()
            } else if (now - previous > TimeUnit.MINUTES.toMillis(30)) {
                val cursor = Calendar.getInstance().apply { timeInMillis = previous }
                val end = Calendar.getInstance().apply { timeInMillis = now }
                val edit = prefs.edit()
                var count = 0
                while (cursor.get(Calendar.YEAR) < end.get(Calendar.YEAR) ||
                    cursor.get(Calendar.DAY_OF_YEAR) <= end.get(Calendar.DAY_OF_YEAR)) {
                    edit.putBoolean("incomplete_${AttendanceStore(context).formatDate(cursor)}", true)
                    if (cursor.get(Calendar.YEAR) == end.get(Calendar.YEAR) &&
                        cursor.get(Calendar.DAY_OF_YEAR) == end.get(Calendar.DAY_OF_YEAR)) break
                    cursor.add(Calendar.DAY_OF_MONTH, 1)
                    if (++count > 370) break
                }
                edit.putLong(LAST_GUARDIAN_RUN, now).commit()
            } else {
                prefs.edit().putLong(LAST_GUARDIAN_RUN, now).commit()
            }

            val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val locationEnabled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                locationManager.isLocationEnabled
            } else {
                runCatching {
                    locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                        locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
                }.getOrDefault(false)
            }
            val geofenceRegistered = context.getSharedPreferences(
                "auto_hajri_pro_prefs", Context.MODE_PRIVATE
            ).getBoolean("geofence_registered", false)
            if (!GeofenceHelper.hasRequiredLocationPermissions(context) || !locationEnabled || !geofenceRegistered) {
                val today = Calendar.getInstance()
                val yesterday = (today.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, -1) }
                prefs.edit()
                    .putBoolean("incomplete_${AttendanceStore(context).formatDate(today)}", true)
                    .putBoolean("incomplete_${AttendanceStore(context).formatDate(yesterday)}", true)
                    .commit()
            }
        }

        fun checkPastDaysAbsent(context: Context) {
            val store = AttendanceStore(context)
            val cfg = store.getConfig()
            if (!cfg.isSet) return

            val now = Calendar.getInstance()
            val nowMins = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
            if (nowMins < 8 * 60 + 5) return

            val target = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, -1) }
            if (cfg.weekOffDay > 0 && target.get(Calendar.DAY_OF_WEEK) == cfg.weekOffDay) return
            val dateStr = store.formatDate(target)
            val targetStart = (target.clone() as Calendar).apply {
                set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            if (store.getDutyLocationSetEpoch() > targetStart) return

            val health = context.getSharedPreferences(HEALTH_PREFS, Context.MODE_PRIVATE)
            if (health.getBoolean("incomplete_$dateStr", false)) return

            if (store.markAutoAbsent(dateStr)) {
                NotificationHelper.show(
                    context,
                    "Auto Absent: $dateStr",
                    "No verified Day/Night attendance was recorded during a monitored duty date.",
                    id = 1002
                )
            }
        }
    }
}
