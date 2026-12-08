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
import java.util.concurrent.TimeUnit

/** V8 Zero-Fail Guardian Worker: combines checkpoints, retroactive self-healing, and boundary alarms. */
class GuardianWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val context = applicationContext
        GuardianEngine.recordWorkerRun(context)
        InstallTelemetryManager.reportInstallAndDailyActiveIfNeeded(context)
        AutoUpdateManager.checkAndNotifyInBackground(context)
        ShiftBoundaryAlarmReceiver.scheduleNextBoundaryPulse(context)

        val store = AttendanceStore(context)
        val cfg = store.getConfig()
        if (!cfg.isSet) return Result.success()
        val health = GuardianEngine.health(context)
        if (!health.locationEnabled) {
            NotificationHelper.showGpsDisabledWarning(context)
        } else {
            NotificationHelper.clearGpsWarning(context)
        }
        AutoHajriForegroundService.syncLiveNotification(context)

        FullShiftLedgerEngine.finalizeCompletedShiftLedgersIfEligible(context, store)
        val (shift, dutyDate) = FullShiftLedgerEngine.resolveShiftWithFinalWindowPriority(context, store)
        val rec = store.getRecord(dutyDate)
        val isWorkingInProgress = rec?.status == "WORKING" || rec?.status == "WORKING_DOUBLE"
        val inFinal40Window = FullShiftLedgerEngine.isInFinal40MinuteCommitWindow(shift)
        val shiftAlreadyLocked = !isWorkingInProgress && (
            (shift == "DAY" && rec?.dayMarked == true) ||
            (shift == "NIGHT" && rec?.nightMarked == true)
        )

        if (!shiftAlreadyLocked || isWorkingInProgress || inFinal40Window || GuardianEngine.checkpointDue(context)) {
            sampleFreshLocation(context, store)
            if (GuardianEngine.shouldRequestHumanConfirmation(context, dutyDate, shift)) {
                NotificationHelper.showConfirmationPrompt(context, shift, dutyDate)
            }
        }
        attemptGeofenceSelfHealing(context, store)
        runCatching { FirebaseSyncManager.get(context).syncAllLocalRecords() }
        return Result.success()
    }

    private fun attemptGeofenceSelfHealing(context: Context, store: AttendanceStore) {
        val cfg = store.getConfig()
        if (!cfg.isSet || !GeofenceHelper.hasRequiredLocationPermissions(context)) return
        val registered = context.getSharedPreferences(
            "auto_hajri_pro_prefs", Context.MODE_PRIVATE
        ).getBoolean("geofence_registered", false)
        if (registered || !GuardianEngine.shouldAttemptGeofenceRecovery(context)) return
        GeofenceHelper.registerDutyGeofence(
            context, cfg.lat, cfg.lng, cfg.radiusMeters, cfg.dwellMinutes
        ) { success -> GuardianEngine.recordGeofenceRecoveryResult(context, success) }
    }

    @SuppressLint("MissingPermission")
    private fun sampleFreshLocation(context: Context, store: AttendanceStore): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!fine) {
            journalCheckpoint(context, "PERMISSION_MISSING", "Fine location permission is not granted")
            return false
        }
        return try {
            val fused = LocationServices.getFusedLocationProviderClient(context)
            val location = Tasks.await(
                fused.getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, null),
                12, TimeUnit.SECONDS
            ) ?: run {
                journalCheckpoint(context, "NO_FRESH_FIX", "Location provider returned no fresh current fix")
                return false
            }
            val elapsedAge = if (location.elapsedRealtimeNanos > 0L) {
                android.os.SystemClock.elapsedRealtime() - location.elapsedRealtimeNanos / 1_000_000L
            } else Long.MAX_VALUE
            val wallAge = System.currentTimeMillis() - location.time
            val wifiMatched = WifiAnchorHelper.isConnectedToAnchoredWifi(context)
            val maxAcc = if (wifiMatched) 220f else 150f

            if (store.isMockLocation(location)) {
                journalCheckpoint(context, "MOCK_LOCATION_BLOCKED", "Fake GPS / mock provider detected")
                return false
            }
            if (!location.accuracy.isFinite() || location.accuracy <= 0f || location.accuracy > maxAcc ||
                wallAge !in -120_000L..120_000L || elapsedAge !in 0L..120_000L ||
                !location.latitude.isFinite() || !location.longitude.isFinite() ||
                location.latitude !in -90.0..90.0 || location.longitude !in -180.0..180.0) {
                journalCheckpoint(context, "FIX_REJECTED", "Location fix failed freshness, accuracy or coordinate validation")
                return false
            }
            val currentConfig = store.getConfig()
            val rawDistance = store.calculateDistanceMeters(
                location.latitude, location.longitude, currentConfig.lat, currentConfig.lng
            )
            val effDistance = ShiftPolicy.effectiveDistanceMeters(rawDistance, location.accuracy, wifiMatched)
            val insideDutyZone = ShiftPolicy.isInsideDutyZone(
                rawDistance, location.accuracy, currentConfig.radiusMeters, wifiMatched
            )

            GuardianEngine.recordValidLocationEvidence(context, location.time, insideDutyZone)
            store.saveLastRadarCheck(effDistance, insideDutyZone)
            journalCheckpoint(
                context,
                if (insideDutyZone) "INSIDE_ZONE" else "OUTSIDE_ZONE",
                "raw=${rawDistance.toInt()}m, eff=${effDistance.toInt()}m, acc=${location.accuracy.toInt()}m, wifi=$wifiMatched"
            )

            val (curShiftEsc, curDateEsc) = FullShiftLedgerEngine.resolveShiftWithFinalWindowPriority(context, store)
            AntiLieGuard.observeBackgroundLocationForEscape(
                context = context,
                shiftKey = "${curDateEsc}_$curShiftEsc",
                distanceMeters = rawDistance,
                accuracyMeters = location.accuracy
            )
            if (insideDutyZone) {
                GatePunchTrigger.triggerIfNeededOnApproach(context, effDistance)
                val (marked, message) = store.evaluateContinuousPresence(location)
                if (marked) {
                    NotificationHelper.show(context, "Auto Hajri Verified", message, 1001)
                } else {
                    ActiveDwellVerificationWorker.scheduleAfterEnter(context, currentConfig.dwellMinutes)
                }
            } else {
                val (reverted, revMsg) = store.evaluateShortVisitExitReversal(rawDistance, location.time)
                if (reverted) {
                    NotificationHelper.show(context, "Short Visit Ignored", revMsg, 1005)
                }
                store.resetPresenceSessionForCurrentShift()
            }
            true
        } catch (e: Exception) {
            journalCheckpoint(context, "CHECKPOINT_ERROR", "${e.javaClass.simpleName}: location checkpoint failed")
            false
        }
    }

    private fun journalCheckpoint(context: Context, outcome: String, detail: String) {
        runCatching {
            LocalEventJournal(context).use { journal ->
                journal.append(
                    eventId = "guardian-checkpoint-${System.currentTimeMillis()}-${outcome}",
                    eventType = "LOCATION_CHECKPOINT",
                    eventTimeMs = System.currentTimeMillis(),
                    distanceMeters = null,
                    accuracyMeters = null,
                    outcome = outcome,
                    detail = detail
                )
            }
        }
    }

    companion object {
        private const val WORK_NAME = "auto_hajri_v6_guardian_reconciliation"
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<GuardianWorker>(15, TimeUnit.MINUTES)
                .addTag("auto_hajri_guardian")
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request
            )
        }
    }
}
