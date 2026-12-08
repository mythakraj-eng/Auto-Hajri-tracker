package com.autohajri.tracker

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.Tasks
import java.util.concurrent.TimeUnit

/**
 * Upgrade 2 & Fix 4: Active Enter-to-Dwell Verification Timer with LocalEventJournal continuity logging.
 */
class ActiveDwellVerificationWorker(
    context: Context,
    params: WorkerParameters
) : Worker(context, params) {

    @SuppressLint("MissingPermission")
    override fun doWork(): Result {
        val context = applicationContext
        val store = AttendanceStore(context)
        val cfg = store.getConfig()
        if (!cfg.isSet) return Result.success()
        val (shift, dutyDate) = FullShiftLedgerEngine.resolveShiftWithFinalWindowPriority(context, store)
        val existingRec = store.getRecord(dutyDate)
        val isWorking = existingRec?.status == "WORKING" || existingRec?.status == "WORKING_DOUBLE"
        val inFinal = FullShiftLedgerEngine.isInFinal40MinuteCommitWindow(shift)
        val alreadyLocked = !isWorking && ((shift == "DAY" && existingRec?.dayMarked == true) || (shift == "NIGHT" && existingRec?.nightMarked == true))
        if (alreadyLocked && !inFinal) return Result.success()
        val (lastDistM, _, _) = store.getLastRadarSummary()
        val cadence = AdaptiveDutyPolicy.evaluate(
            distanceToCompanyMeters = if (lastDistM >= 0f) lastDistM else 500f,
            radiusMeters = cfg.radiusMeters,
            isCurrentlyWorking = isWorking,
            isInFinalCommitWindow = inFinal,
            isVillageLeaveActive = lastDistM > 35_000f
        )

        val hasFine = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFine) return Result.success()

        try {
            val fused = LocationServices.getFusedLocationProviderClient(context)
            val loc = runCatching {
                Tasks.await(
                    fused.getCurrentLocation(if (cadence.allowHighAccuracyGps) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY, null),
                    12,
                    TimeUnit.SECONDS
                )
            }.getOrNull() ?: runCatching {
                Tasks.await(
                    fused.getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, null),
                    10,
                    TimeUnit.SECONDS
                )
            }.getOrNull()

            if (loc != null) {
                val wifiMatched = WifiAnchorHelper.isConnectedToAnchoredWifi(context)
                val rawDist = store.calculateDistanceMeters(loc.latitude, loc.longitude, cfg.lat, cfg.lng)
                val effDist = ShiftPolicy.effectiveDistanceMeters(rawDist, loc.accuracy, wifiMatched)
                val inside = ShiftPolicy.isInsideDutyZone(rawDist, loc.accuracy, cfg.radiusMeters, wifiMatched)
                GuardianEngine.recordValidLocationEvidence(context, loc.time, inside)

                // Append to LocalEventJournal so Retroactive Journal Self-Healing sees unbroken presence
                runCatching {
                    LocalEventJournal(context).use { journal ->
                        journal.append(
                            eventId = "active-dwell-${loc.time}-${if (inside) "in" else "out"}",
                            eventType = "ACTIVE_DWELL_CHECK",
                            eventTimeMs = loc.time,
                            distanceMeters = effDist,
                            accuracyMeters = loc.accuracy,
                            outcome = if (inside) "INSIDE_ZONE" else "OUTSIDE_ZONE",
                            detail = "Active dwell verification sample (raw=${rawDist.toInt()}m, eff=${effDist.toInt()}m, wifi=$wifiMatched)"
                        )
                    }
                }

                val (marked, msg) = store.evaluateContinuousPresence(loc)
                if (marked) {
                    AutoHajriForegroundService.syncLiveNotification(context)
                }
            }
        } catch (_: Exception) {
        }
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "auto_hajri_v8_active_dwell_verifier"

        fun scheduleAfterEnter(context: Context, dwellMinutes: Int) {
            val delaySeconds = (dwellMinutes.coerceAtLeast(1) * 60L) + 20L
            val request = OneTimeWorkRequestBuilder<ActiveDwellVerificationWorker>()
                .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
                .addTag("auto_hajri_active_dwell")
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }

        fun triggerImmediateCheck(context: Context) {
            val request = OneTimeWorkRequestBuilder<ActiveDwellVerificationWorker>()
                .addTag("auto_hajri_immediate_pulse")
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                "${WORK_NAME}_immediate",
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}
