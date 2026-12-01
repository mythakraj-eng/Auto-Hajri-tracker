package com.autohajri.tracker

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.random.Random

/**
 * V8 Zero-Fail Intelligent Guardian Coordinator.
 */
object GuardianEngine {
    private const val PREFS = "auto_hajri_guardian_v6"
    private const val LAST_RUN = "last_worker_run_ms"
    private const val LAST_EVIDENCE = "last_valid_location_evidence_ms"
    private const val LAST_EVIDENCE_INSIDE = "last_valid_location_inside_zone"
    private const val NEXT_CHECKPOINT = "next_checkpoint_elapsed_ms"
    private const val LAST_PROMPT = "last_confirmation_prompt_ms"
    private const val LAST_CONFIRMATION = "last_self_confirmation_ms"
    private const val LAST_CONFIRMATION_SHIFT = "last_self_confirmation_shift"
    private const val LAST_CONFIRMATION_DATE = "last_self_confirmation_date"
    private const val LAST_RECOVERY_ATTEMPT = "last_geofence_recovery_attempt_ms"
    private const val LAST_WALL_CLOCK = "last_wall_clock_ms"
    private const val LAST_ELAPSED_CLOCK = "last_elapsed_clock_ms"
    private const val CLOCK_ANOMALY = "clock_integrity_anomaly"
    private const val LAST_BATTERY_MODE = "last_battery_mode"

    data class Health(
        val state: String,
        val lastRunMs: Long,
        val lastEvidenceMs: Long,
        val locationPermission: Boolean,
        val locationEnabled: Boolean,
        val geofenceRegistered: Boolean,
        val batteryUnrestricted: Boolean
    )

    private fun prefs(context: Context) = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        } else {
            true
        }
    }

    fun recordWorkerRun(context: Context) {
        val nowWall = System.currentTimeMillis()
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val p = prefs(context)
        val oldWall = p.getLong(LAST_WALL_CLOCK, 0L)
        val oldElapsed = p.getLong(LAST_ELAPSED_CLOCK, 0L)
        if (oldWall > 0L && oldElapsed > 0L && nowElapsed >= oldElapsed) {
            val wallDelta = nowWall - oldWall
            val elapsedDelta = nowElapsed - oldElapsed
            if (kotlin.math.abs(wallDelta - elapsedDelta) > 5L * 60_000L) {
                p.edit().putBoolean(CLOCK_ANOMALY, true).apply()
                val health = context.getSharedPreferences("auto_hajri_health", Context.MODE_PRIVATE)
                val store = AttendanceStore(context)
                val today = Calendar.getInstance()
                val yesterday = (today.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, -1) }
                health.edit()
                    .putBoolean("incomplete_${store.formatDate(today)}", true)
                    .putBoolean("incomplete_${store.formatDate(yesterday)}", true)
                    .apply()
                LocalEventJournal(context).use { journal ->
                    journal.append(
                        eventId = "clock-anomaly-$nowWall", eventType = "CLOCK_INTEGRITY",
                        eventTimeMs = nowWall, distanceMeters = null, accuracyMeters = null,
                        outcome = "REVIEW_REQUIRED",
                        detail = "Wall clock changed by more than five minutes relative to monotonic elapsed time"
                    )
                }
            }
        }
        p.edit().putLong(LAST_RUN, nowWall)
            .putLong(LAST_WALL_CLOCK, nowWall)
            .putLong(LAST_ELAPSED_CLOCK, nowElapsed).apply()
    }

    enum class BatteryMode { NORMAL, POWER_SAVE, LOW_BATTERY }
    enum class PresenceState { VERIFIED, PROBABLE, SELF_CONFIRMED, UNCERTAIN, OUTSIDE_ZONE }

    fun batteryMode(context: Context): BatteryMode {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val mode = when {
            level in 0..15 -> BatteryMode.LOW_BATTERY
            pm.isPowerSaveMode -> BatteryMode.POWER_SAVE
            else -> BatteryMode.NORMAL
        }
        prefs(context).edit().putString(LAST_BATTERY_MODE, mode.name).apply()
        return mode
    }

    fun checkpointIntervalMinutes(context: Context): Long = when (batteryMode(context)) {
        BatteryMode.NORMAL -> Random.nextLong(60L, 105L)
        BatteryMode.POWER_SAVE -> Random.nextLong(120L, 180L)
        BatteryMode.LOW_BATTERY -> Random.nextLong(150L, 210L)
    }

    fun clockIntegrityOk(context: Context): Boolean =
        !prefs(context).getBoolean(CLOCK_ANOMALY, false)

    fun acknowledgeClockIntegrityReview(context: Context) {
        prefs(context).edit().putBoolean(CLOCK_ANOMALY, false).apply()
        LocalEventJournal(context).use { journal ->
            journal.append(
                eventId = "clock-review-ack-${System.currentTimeMillis()}",
                eventType = "CLOCK_INTEGRITY_REVIEW", eventTimeMs = System.currentTimeMillis(),
                distanceMeters = null, accuracyMeters = null, outcome = "USER_ACKNOWLEDGED",
                detail = "User acknowledged checking the device date and time; affected duty dates remain incomplete"
            )
        }
    }

    fun shouldAttemptGeofenceRecovery(context: Context, now: Long = System.currentTimeMillis()): Boolean {
        val p = prefs(context)
        val last = p.getLong(LAST_RECOVERY_ATTEMPT, 0L)
        if (p.getBoolean("geofence_recovery_in_flight", false)) {
            if (now - last < 15L * 60_000L) return false
            p.edit().putBoolean("geofence_recovery_in_flight", false).apply()
        }
        if (now - last < 2L * 60L * 60_000L) return false
        p.edit().putLong(LAST_RECOVERY_ATTEMPT, now)
            .putBoolean("geofence_recovery_in_flight", true).apply()
        return true
    }

    fun recordGeofenceRecoveryResult(context: Context, success: Boolean) {
        prefs(context).edit().putBoolean("geofence_recovery_in_flight", false)
            .putBoolean("last_geofence_recovery_success", success)
            .putLong("last_geofence_recovery_result_ms", System.currentTimeMillis()).apply()
    }

    fun presenceState(context: Context, dutyDate: String, shift: String): PresenceState {
        val store = AttendanceStore(context)
        val record = store.getRecord(dutyDate)
        val marked = if (shift == "DAY") record?.dayMarked == true else record?.nightMarked == true
        if (marked) return PresenceState.VERIFIED
        val p = prefs(context)
        val now = System.currentTimeMillis()
        val confirm = p.getLong(LAST_CONFIRMATION, 0L)
        val sameConfirmedShift = p.getString(LAST_CONFIRMATION_SHIFT, "") == shift &&
            p.getString(LAST_CONFIRMATION_DATE, "") == dutyDate
        if (sameConfirmedShift && confirm > 0L && now - confirm < 2L * 60L * 60_000L) {
            return PresenceState.SELF_CONFIRMED
        }
        val evidence = p.getLong(LAST_EVIDENCE, 0L)
        val inside = p.getBoolean(LAST_EVIDENCE_INSIDE, false)
        val shiftStart = runCatching {
            val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(dutyDate) ?: Date(0L)
            Calendar.getInstance().apply {
                time = parsed
                set(Calendar.HOUR_OF_DAY, if (shift == "DAY") 8 else 20)
                set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        }.getOrDefault(Long.MAX_VALUE)
        if (evidence >= shiftStart && now - evidence in 0L until 2L * 60L * 60_000L) {
            return if (inside) PresenceState.PROBABLE else PresenceState.OUTSIDE_ZONE
        }
        return PresenceState.UNCERTAIN
    }

    fun recordValidLocationEvidence(
        context: Context,
        eventTimeMs: Long = System.currentTimeMillis(),
        insideDutyZone: Boolean? = null
    ) {
        val p = prefs(context)
        val previous = p.getLong(LAST_EVIDENCE, 0L)
        if (eventTimeMs > previous && eventTimeMs <= System.currentTimeMillis() + 120_000L) {
            val editor = p.edit().putLong(LAST_EVIDENCE, eventTimeMs)
            if (insideDutyZone != null) editor.putBoolean(LAST_EVIDENCE_INSIDE, insideDutyZone)
            editor.apply()
        }
    }

    fun checkpointDue(
        context: Context,
        now: Long = android.os.SystemClock.elapsedRealtime()
    ): Boolean {
        val p = prefs(context)
        val next = p.getLong(NEXT_CHECKPOINT, 0L)
        if (next == 0L || now >= next) {
            val delay = checkpointIntervalMinutes(context) * 60_000L
            p.edit().putLong(NEXT_CHECKPOINT, now + delay).apply()
            return true
        }
        return false
    }

    fun health(context: Context): Health {
        val fine = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val background = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val enabled = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) lm.isLocationEnabled
            else lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }.getOrDefault(false)
        val registered = context.getSharedPreferences(
            "auto_hajri_pro_prefs", Context.MODE_PRIVATE
        ).getBoolean("geofence_registered", false)
        val batteryUnrestricted = isIgnoringBatteryOptimizations(context)
        val lastRun = prefs(context).getLong(LAST_RUN, 0L)
        val lastEvidence = prefs(context).getLong(LAST_EVIDENCE, 0L)
        val state = when {
            !fine || !background -> "PERMISSION_REQUIRED"
            !clockIntegrityOk(context) -> "CLOCK_REVIEW_REQUIRED"
            !enabled -> "LOCATION_DISABLED"
            !batteryUnrestricted -> "BATTERY_OPTIMIZED"
            !registered -> "GEOFENCE_NOT_CONFIRMED"
            lastRun == 0L -> "WAITING_FOR_GUARDIAN"
            System.currentTimeMillis() - lastRun > 45L * 60_000L -> "GUARDIAN_DELAYED"
            else -> "MONITORING_READY"
        }
        return Health(state, lastRun, lastEvidence, fine && background, enabled, registered, batteryUnrestricted)
    }

    fun shouldRequestHumanConfirmation(context: Context, dutyDate: String, shift: String): Boolean {
        val store = AttendanceStore(context)
        val record = store.getRecord(dutyDate)
        val marked = if (shift == "DAY") record?.dayMarked == true else record?.nightMarked == true
        if (marked) return false
        val now = System.currentTimeMillis()
        val p = prefs(context)
        val lastEvidence = p.getLong(LAST_EVIDENCE, 0L)
        val lastPrompt = p.getLong(LAST_PROMPT, 0L)
        val shiftStart = runCatching {
            val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(dutyDate) ?: Date(0L)
            Calendar.getInstance().apply {
                time = parsed
                set(Calendar.HOUR_OF_DAY, if (shift == "DAY") 8 else 20)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        }.getOrDefault(now)
        val shiftHasRunTwoHours = now - shiftStart >= 120L * 60_000L
        val lastEvidenceInside = p.getBoolean(LAST_EVIDENCE_INSIDE, false)
        val evidenceStale = when {
            lastEvidence == 0L -> shiftHasRunTwoHours
            lastEvidence >= shiftStart && lastEvidenceInside -> shiftHasRunTwoHours
            else -> now - maxOf(lastEvidence, shiftStart) >= 120L * 60_000L
        }
        val promptCooldownPassed = lastPrompt == 0L || now - lastPrompt >= 120L * 60_000L
        if (evidenceStale && promptCooldownPassed) {
            p.edit().putLong(LAST_PROMPT, now).apply()
            return true
        }
        return false
    }

    fun recordSelfConfirmation(context: Context, shift: String = "UNKNOWN", dutyDate: String = "UNKNOWN") {
        val now = System.currentTimeMillis()
        prefs(context).edit().putLong(LAST_CONFIRMATION, now)
            .putLong(LAST_PROMPT, now)
            .putString(LAST_CONFIRMATION_SHIFT, shift)
            .putString(LAST_CONFIRMATION_DATE, dutyDate).apply()
        LocalEventJournal(context).use { journal ->
            journal.append(
                eventId = "self-confirm-${UUID.randomUUID()}",
                eventType = "SELF_CONFIRMATION",
                eventTimeMs = now,
                distanceMeters = null,
                accuracyMeters = null,
                outcome = "SELF_REPORTED_NOT_GPS_VERIFIED",
                detail = "Worker self-reported $shift duty for $dutyDate; this is not independent location proof"
            )
        }
    }

    fun activeShiftAndDutyDate(context: Context): Pair<String, String> =
        AttendanceStore(context).resolveShiftAndDutyDate()
}
