package com.autohajri.tracker

import android.content.Context
import android.location.Location
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class DutyConfig(
    val lat: Double,
    val lng: Double,
    val radiusMeters: Float,
    val dwellMinutes: Int,
    val weekOffDay: Int,
    val isSet: Boolean
)

data class HajriRecord(
    val date: String,
    val dayMarked: Boolean,
    val dayTime: String,
    val nightMarked: Boolean,
    val nightTime: String,
    val status: String, // PRESENT, DOUBLE, SHIFT_CHANGE, ABSENT
    val note: String
) {
    fun hajriUnits(): Int {
        return when (status) {
            "DOUBLE" -> 2
            "PRESENT", "SHIFT_CHANGE", "WORKING_DOUBLE" -> 1
            else -> 0
        }
    }
}

class AttendanceStore(context: Context) {
    companion object {
        private val RECORD_LOCK = Any()
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("auto_hajri_pro_prefs", Context.MODE_PRIVATE)
    private val database = LocalAttendanceDatabase(appContext).also {
        it.migrateLegacyJsonIfNeeded(appContext)
    }

    fun formatDate(cal: Calendar): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)

    fun todayStr(): String = formatDate(Calendar.getInstance())

    fun nowTimeStr(cal: Calendar = Calendar.getInstance()): String =
        SimpleDateFormat("hh:mm a", Locale.US).format(cal.time)

    fun saveDutyLocation(lat: Double, lng: Double, radiusMeters: Float = 150f) {
        require(lat.isFinite() && lat in -90.0..90.0) { "Invalid latitude" }
        require(lng.isFinite() && lng in -180.0..180.0) { "Invalid longitude" }
        require(radiusMeters.isFinite() && radiusMeters in 50f..1000f) { "Invalid geofence radius" }
        prefs.edit()
            .putBoolean("duty_set", true)
            .putString("duty_lat", lat.toString())
            .putString("duty_lng", lng.toString())
            .putFloat("duty_radius", radiusMeters)
            .putLong("duty_set_epoch", System.currentTimeMillis())
            .commit().also { check(it) { "Unable to save work location" } }
        SpatialReinforcementEngine.registerSoftSeedReference(appContext, lat, lng, isManualLock = true)
        WifiAnchorHelper.learnCurrentWifiAnchor(appContext, clearExisting = true)
        WorkEnvironmentClassifier.captureDayOneWorkAnchor(appContext, this)
        PermanentHajriVault.backupAsync(appContext)
        val curCfg = getConfig()
        FirebaseSyncManager.get(appContext).onLocalDutyConfigUpdated(
            lat = lat,
            lng = lng,
            radiusMeters = radiusMeters,
            dwellMinutes = curCfg.dwellMinutes,
            weekOffDay = curCfg.weekOffDay
        )
    }

    /**
     * Silently updates the converged shop-floor center discovered by SpatialReinforcementEngine
     * without wiping the initial gate seed reference.
     */
    fun updateConvergedDutyCoordinatesSilently(convergedLat: Double, convergedLng: Double) {
        if (!convergedLat.isFinite() || !convergedLng.isFinite()) return
        if (convergedLat == 0.0 && convergedLng == 0.0) return
        prefs.edit()
            .putBoolean("duty_set", true)
            .putString("duty_lat", convergedLat.toString())
            .putString("duty_lng", convergedLng.toString())
            .apply()
    }

    fun saveProtectionRules(radiusMeters: Float, dwellMinutes: Int, weekOffDay: Int) {
        prefs.edit()
            .putFloat("duty_radius", radiusMeters)
            .putInt("dwell_minutes", dwellMinutes)
            .putInt("week_off", weekOffDay)
            .commit()
        val curCfg = getConfig()
        FirebaseSyncManager.get(appContext).onLocalDutyConfigUpdated(
            lat = curCfg.lat,
            lng = curCfg.lng,
            radiusMeters = radiusMeters,
            dwellMinutes = dwellMinutes,
            weekOffDay = weekOffDay
        )
    }

    fun getDutyLocationSetEpoch(): Long = prefs.getLong("duty_set_epoch", 0L)

    fun getConfig(): DutyConfig {
        val isSet = prefs.getBoolean("duty_set", false)
        val lat = prefs.getString("duty_lat", "0.0")?.toDoubleOrNull() ?: 0.0
        val lng = prefs.getString("duty_lng", "0.0")?.toDoubleOrNull() ?: 0.0
        val radius = prefs.getFloat("duty_radius", 150f)
        val dwell = prefs.getInt("dwell_minutes", 15)
        val weekOff = prefs.getInt("week_off", Calendar.SUNDAY)
        return DutyConfig(lat, lng, radius, dwell, weekOff, isSet)
    }

    fun saveLastRadarCheck(distanceMeters: Float, insideZone: Boolean) {
        prefs.edit()
            .putFloat("last_distance_m", distanceMeters)
            .putBoolean("last_inside_zone", insideZone)
            .putString("last_radar_time", nowTimeStr())
            .apply()
    }

    fun getLastRadarSummary(): Triple<Float, Boolean, String> {
        val dist = prefs.getFloat("last_distance_m", -1f)
        val inside = prefs.getBoolean("last_inside_zone", false)
        val time = prefs.getString("last_radar_time", "") ?: ""
        return Triple(dist, inside, time)
    }

    fun calculateDistanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Float {
        val res = FloatArray(1)
        Location.distanceBetween(lat1, lng1, lat2, lng2, res)
        return res[0]
    }

    fun resolveShiftAndDutyDate(cal: Calendar = Calendar.getInstance()): Pair<String, String> =
        ShiftPolicy.resolve(cal)

    /**
     * V10.2: Updates today's record to live "WORKING" (⏳) or "WORKING_DOUBLE" (P⏳)
     * while the 12-hour shift is in progress (before the Last-40-Minutes Final Commit window).
     */
    fun saveWorkingInProgressState(
        dutyDate: String,
        shift: String,
        checkInTimeStr: String,
        isDoubleInProgress: Boolean,
        progressNote: String
    ) {
        synchronized(RECORD_LOCK) {
            val existing = getRecord(dutyDate)
            if (shift == "DAY" && existing?.dayMarked == true && existing.status != "WORKING") return
            if (shift == "NIGHT" && existing?.nightMarked == true && existing.status != "WORKING" && existing.status != "WORKING_DOUBLE") return

            val newStatus = if (isDoubleInProgress || existing?.dayMarked == true || existing?.nightMarked == true) {
                "WORKING_DOUBLE"
            } else {
                "WORKING"
            }
            val dTime = if (shift == "DAY") {
                existing?.dayTime?.ifBlank { checkInTimeStr } ?: checkInTimeStr
            } else {
                existing?.dayTime ?: ""
            }
            val nTime = if (shift == "NIGHT") {
                existing?.nightTime?.ifBlank { checkInTimeStr } ?: checkInTimeStr
            } else {
                existing?.nightTime ?: ""
            }
            saveRecord(
                HajriRecord(
                    date = dutyDate,
                    dayMarked = existing?.dayMarked == true,
                    dayTime = dTime,
                    nightMarked = existing?.nightMarked == true,
                    nightTime = nTime,
                    status = newStatus,
                    note = progressNote
                )
            )
        }
    }

    /**
     * V10.2: Called when the worker reaches the Last-40-Minutes Final Commit Window
     * (07:20 PM for Day Shift / 07:20 AM for Night Shift, or retroactive post-shift finalize)
     * to permanently lock P (1 Hajri) or PP (2 Hajri Double Duty).
     */
    fun commitFinalVerifiedShift(
        dutyDate: String,
        shift: String,
        checkInTimeStr: String,
        cal: Calendar = Calendar.getInstance(),
        sourceTag: String = "12H Full-Shift Verified"
    ): Pair<Boolean, String> {
        return synchronized(RECORD_LOCK) {
            val existing = getRecord(dutyDate)
            val timeNow = nowTimeStr(cal)
            val effectiveInTime = checkInTimeStr.ifBlank { timeNow }

            if (shift == "DAY" && existing?.dayMarked == true && existing.status != "WORKING" && existing.status != "WORKING_DOUBLE") {
                return@synchronized false to "Day Shift already locked (${existing.dayTime})"
            }
            if (shift == "NIGHT" && existing?.nightMarked == true && existing.status != "WORKING" && existing.status != "WORKING_DOUBLE") {
                return@synchronized false to "Night Shift already locked (${existing.nightTime})"
            }

            WifiAnchorHelper.learnCurrentWifiAnchor(appContext)
            WorkEnvironmentClassifier.observeVerifiedWorkSample(appContext, this)
    
            val yestCal = Calendar.getInstance().apply {
                val parts = dutyDate.split("-").map { it.toInt() }
                set(parts[0], parts[1] - 1, parts[2], 12, 0, 0)
                add(Calendar.DAY_OF_MONTH, -1)
            }
            val yesterdayRec = getRecord(formatDate(yestCal))

            val dayMarked = (existing?.dayMarked == true) || (shift == "DAY")
            val dayTime = if (shift == "DAY") (existing?.dayTime?.ifBlank { effectiveInTime } ?: effectiveInTime) else (existing?.dayTime ?: "")
            val nightMarked = (existing?.nightMarked == true) || (shift == "NIGHT")
            val nightTime = if (shift == "NIGHT") (existing?.nightTime?.ifBlank { effectiveInTime } ?: effectiveInTime) else (existing?.nightTime ?: "")

            val (newStatus, note) = when {
                dayMarked && nightMarked -> {
                    "DOUBLE" to "Double Hajri PP (24H Day + Night Full-Shift Verified · Locked @ $timeNow)"
                }
                shift == "DAY" && yesterdayRec?.nightMarked == true -> {
                    "SHIFT_CHANGE" to "Shift Change ⇄ (Night ➔ Day Full-Shift Verified · Locked @ $timeNow)"
                }
                shift == "NIGHT" && yesterdayRec?.dayMarked == true && !dayMarked -> {
                    "SHIFT_CHANGE" to "Shift Change ⇄ (Day ➔ Night Full-Shift Verified · Locked @ $timeNow)"
                }
                shift == "DAY" -> {
                    "PRESENT" to "Day Shift P (08:00–20:00 · In: $dayTime · Final Locked @ $timeNow · $sourceTag)"
                }
                else -> {
                    "PRESENT" to "Night Shift P (20:00–08:00 · In: $nightTime · Final Locked @ $timeNow · $sourceTag)"
                }
            }

            saveRecord(
                HajriRecord(
                    date = dutyDate,
                    dayMarked = dayMarked,
                    dayTime = dayTime,
                    nightMarked = nightMarked,
                    nightTime = nightTime,
                    status = newStatus,
                    note = note
                )
            )
            return@synchronized true to note
        }
    }

    /**
     * Reverts a tentative WORKING_DOUBLE (P⏳) back to clean single PRESENT (P)
     * when a Company Room resident sleeps in their room or leaves after shift 1.
     */
    fun restoreSingleShiftFromCancelledDouble(dutyDate: String) {
        synchronized(RECORD_LOCK) {
            val existing = getRecord(dutyDate) ?: return
            if (existing.dayMarked && !existing.nightMarked) {
                saveRecord(
                    existing.copy(
                        nightTime = "",
                        status = "PRESENT",
                        note = "Day Shift P (08:00–20:00) · Night Room Rest / Handover Ignored (False PP Prevented)"
                    )
                )
            } else if (existing.nightMarked && !existing.dayMarked) {
                saveRecord(
                    existing.copy(
                        dayTime = "",
                        status = "PRESENT",
                        note = "Night Shift P (20:00–08:00) · Day Room Rest Ignored (False PP Prevented)"
                    )
                )
            }
        }
    }

    fun clearUnfinishedWorkingRecord(dutyDate: String) {
        synchronized(RECORD_LOCK) {
            val existing = getRecord(dutyDate) ?: return
            if (existing.status == "WORKING" && !existing.dayMarked && !existing.nightMarked) {
                database.delete(dutyDate)
                PermanentHajriVault.backupAsync(appContext)
                FirebaseSyncManager.get(appContext).deleteRemoteRecord(dutyDate)
            }
        }
    }

    /**
     * V10.5: Downgrades a false DOUBLE (PP) back to single PRESENT (P) when
     * OutOfBoxTruthEngine detects 0 Silicon Steps + Company Room Sleep during Night Shift.
     */
    fun downgradeFalseDoubleToSingleDayPresent(dutyDate: String, reason: String) {
        synchronized(RECORD_LOCK) {
            val existing = getRecord(dutyDate) ?: return
            if (existing.status == "DOUBLE" || existing.status == "WORKING_DOUBLE") {
                saveRecord(
                    HajriRecord(
                        date = dutyDate,
                        dayMarked = true,
                        dayTime = existing.dayTime.ifBlank { "08:15 AM" },
                        nightMarked = false,
                        nightTime = "",
                        status = "PRESENT",
                        note = reason
                    )
                )
            }
        }
    }

    fun applyMasterRecordOverride(record: HajriRecord) {
        synchronized(RECORD_LOCK) {
            database.save(record)
            PermanentHajriVault.backupAsync(appContext)
        }
    }

    fun deleteRecordLocallyOnly(dateStr: String) {
        synchronized(RECORD_LOCK) {
            database.delete(dateStr)
            PermanentHajriVault.backupAsync(appContext)
        }
    }

    fun recordAutoArrival(
        cal: Calendar = Calendar.getInstance(),
        sourceTag: String = "GPS Dwell"
    ): Pair<Boolean, String> {
        val outcome = FullShiftLedgerEngine.recordWorkFloorObservation(
            context = appContext,
            store = this,
            location = null,
            cal = cal,
            sourceTag = sourceTag
        )
        if (outcome.committedFinalHajri || outcome.isWorkingInProgress) {
            return outcome.committedFinalHajri to outcome.statusText
        }
        return false to outcome.statusText
    }

    @Suppress("unused")
    private fun legacyImmediateArrivalUnused(cal: Calendar, sourceTag: String): Pair<Boolean, String> {
        return synchronized(RECORD_LOCK) {
            val (shift, dutyDate) = resolveShiftAndDutyDate(cal)
            val existing = getRecord(dutyDate)
            val timeNow = nowTimeStr(cal)

            // 1. Meal / Lunch / Tea Break Deduplication
            if (shift == "DAY" && existing?.dayMarked == true) {
                return@synchronized false to "Day Shift pehle se marked hai (${existing.dayTime}) — Meal/Break entry ignored"
            }
            if (shift == "NIGHT" && existing?.nightMarked == true) {
                return@synchronized false to "Night Shift pehle se marked hai (${existing.nightTime}) — Dinner/Break entry ignored"
            }

            // Snapshot previous state before committing so Upgrade 7 (Short-Visit Reversal) can cleanly revert if worker leaves within 35 mins
            savePreArrivalSnapshot(dutyDate, shift, existing, cal.timeInMillis)
            WifiAnchorHelper.learnCurrentWifiAnchor(appContext)

            val yestCal = Calendar.getInstance().apply {
                val parts = dutyDate.split("-").map { it.toInt() }
                set(parts[0], parts[1] - 1, parts[2], 12, 0, 0)
                add(Calendar.DAY_OF_MONTH, -1)
            }
            val yesterdayRec = getRecord(formatDate(yestCal))

            val dayMarked = (existing?.dayMarked == true) || (shift == "DAY")
            val dayTime = if (shift == "DAY") timeNow else (existing?.dayTime ?: "")
            val nightMarked = (existing?.nightMarked == true) || (shift == "NIGHT")
            val nightTime = if (shift == "NIGHT") timeNow else (existing?.nightTime ?: "")

            val (newStatus, note) = when {
                dayMarked && nightMarked -> {
                    "DOUBLE" to "Double Hajri 2x (Day + Night Continuous Duty)"
                }
                shift == "DAY" && yesterdayRec?.nightMarked == true -> {
                    "SHIFT_CHANGE" to "Shift Change (Night ➔ Day Continuous/Transition)"
                }
                shift == "NIGHT" && yesterdayRec?.dayMarked == true && !dayMarked -> {
                    "SHIFT_CHANGE" to "Shift Change (Day ➔ Night Rotation)"
                }
                shift == "DAY" -> {
                    "PRESENT" to "Day Shift (08:00 – 20:00) · Verified ($sourceTag)"
                }
                else -> {
                    "PRESENT" to "Night Shift (20:00 – 08:00) · Verified ($sourceTag)"
                }
            }

            saveRecord(
                HajriRecord(
                    date = dutyDate,
                    dayMarked = dayMarked,
                    dayTime = dayTime,
                    nightMarked = nightMarked,
                    nightTime = nightTime,
                    status = newStatus,
                    note = note
                )
            )
            return@synchronized true to "$note @ $timeNow"
        }
    }

    private fun savePreArrivalSnapshot(
        dutyDate: String,
        shift: String,
        previous: HajriRecord?,
        arrivalEpochMs: Long
    ) {
        val keyPrefix = "arrival_guard_${dutyDate}_$shift"
        val entryEpochKey = "continuous_entry_epoch_${dutyDate}_$shift"
        val firstSeenMs = prefs.getLong(entryEpochKey, 0L).takeIf { it > 0L }
            ?: (arrivalEpochMs - getConfig().dwellMinutes * 60_000L)
        val editor = prefs.edit()
            .putLong("${keyPrefix}_entry_ms", firstSeenMs)
            .putLong("${keyPrefix}_commit_ms", arrivalEpochMs)
            .putBoolean("${keyPrefix}_had_prev", previous != null)
        if (previous != null) {
            val prevJson = JSONObject().apply {
                put("dayMarked", previous.dayMarked)
                put("dayTime", previous.dayTime)
                put("nightMarked", previous.nightMarked)
                put("nightTime", previous.nightTime)
                put("status", previous.status)
                put("note", previous.note)
            }.toString()
            editor.putString("${keyPrefix}_prev_json", prevJson)
        }
        editor.apply()
    }

    /**
     * Upgrade 7: Smart 35-Minute Short-Visit Reversal Guard.
     */
    fun evaluateShortVisitExitReversal(
        rawDistanceMeters: Float,
        nowMs: Long = System.currentTimeMillis()
    ): Pair<Boolean, String> {
        return synchronized(RECORD_LOCK) {
            val cfg = getConfig()
            if (!cfg.isSet) return@synchronized false to "Not configured"
            WorkEnvironmentClassifier.observeOutsideOrRestSample(appContext, this)
            val (shift, dutyDate) = resolveShiftAndDutyDate(
                Calendar.getInstance().apply { timeInMillis = nowMs }
            )
            val current = getRecord(dutyDate) ?: return@synchronized false to "No record"
            // If worker was only in tentative WORKING_DOUBLE (P⏳) during handover and left the factory (>350m),
            // revert WORKING_DOUBLE back to single P so false PP never sticks!
            if (current.status == "WORKING_DOUBLE" && rawDistanceMeters >= maxOf(350f, cfg.radiusMeters * 2.0f)) {
                restoreSingleShiftFromCancelledDouble(dutyDate)
                resetPresenceSessionForCurrentShift()
                return@synchronized true to "Post-shift exit detected — kept single P (False PP prevented)"
            }
            if (current.status == "DOUBLE" || (current.dayMarked && current.nightMarked)) {
                return@synchronized false to "Verified Double Duty (PP) protected"
            }
            if (current.status == "WORKING") {
                clearUnfinishedWorkingRecord(dutyDate)
                resetPresenceSessionForCurrentShift()
                AutoHajriForegroundService.syncLiveNotification(appContext)
                return@synchronized true to "Worker left company (${rawDistanceMeters.toInt()}m) — Working ⏳ cleared & dwelling stopped"
            }
            if (current.status == "WORKING_DOUBLE") {
                restoreSingleShiftFromCancelledDouble(dutyDate)
                resetPresenceSessionForCurrentShift()
                AutoHajriForegroundService.syncLiveNotification(appContext)
                return@synchronized true to "Worker left company (${rawDistanceMeters.toInt()}m) — Kept single P & dwelling stopped"
            }
            val shiftMarked = if (shift == "DAY") current.dayMarked else current.nightMarked
            if (!shiftMarked) return@synchronized false to "Shift not marked"

            val keyPrefix = "arrival_guard_${dutyDate}_$shift"
            val entryMs = prefs.getLong("${keyPrefix}_entry_ms", 0L)
            if (!ShiftPolicy.shouldRevertShortVisit(entryMs, nowMs, rawDistanceMeters, cfg.radiusMeters)) {
                return@synchronized false to "Stay exceeds short-visit reversal window"
            }

            val hadPrev = prefs.getBoolean("${keyPrefix}_had_prev", false)
            val prevJsonStr = prefs.getString("${keyPrefix}_prev_json", null)
            if (hadPrev && !prevJsonStr.isNullOrBlank()) {
                val obj = JSONObject(prevJsonStr)
                val restored = HajriRecord(
                    date = dutyDate,
                    dayMarked = obj.optBoolean("dayMarked", false),
                    dayTime = obj.optString("dayTime", ""),
                    nightMarked = obj.optBoolean("nightMarked", false),
                    nightTime = obj.optString("nightTime", ""),
                    status = obj.optString("status", "PRESENT"),
                    note = obj.optString("note", "")
                )
                saveRecord(restored)
            } else {
                database.delete(dutyDate)
            }
            resetPresenceSessionForCurrentShift()
            prefs.edit()
                .remove("${keyPrefix}_entry_ms")
                .remove("${keyPrefix}_commit_ms")
                .remove("${keyPrefix}_had_prev")
                .remove("${keyPrefix}_prev_json")
                .apply()

            val stayMins = ((nowMs - entryMs) / 60_000L).coerceAtLeast(1L)
            runCatching {
                LocalEventJournal(appContext).use { journal ->
                    journal.append(
                        eventId = "short-visit-revert-$dutyDate-$shift-$nowMs",
                        eventType = "SHORT_VISIT_REVERTED",
                        eventTimeMs = nowMs,
                        distanceMeters = rawDistanceMeters,
                        accuracyMeters = null,
                        outcome = "REVERTED",
                        detail = "Short visit (${stayMins}m < 35m) reverted after confirmed exit (${rawDistanceMeters.toInt()}m)"
                    )
                }
            }
            return@synchronized true to "Short company visit (${stayMins}m) ignored — False Hajri prevented"
        }
    }

    /**
     * Upgrade 1, 5 & 6: Accuracy-Weighted Indoor GPS + Retroactive Journal Self-Healing.
     */

    /** V8 Enterprise Anti-Spoofing: Detects Fake GPS / Mock Location apps on Android API 24..34 */
    fun isMockLocation(location: Location): Boolean {
        return try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                location.isMock
            } else {
                @Suppress("DEPRECATION")
                location.isFromMockProvider
            }
        } catch (_: Exception) {
            false
        }
    }

    fun evaluateContinuousPresence(location: Location): Pair<Boolean, String> {
        if (isMockLocation(location)) {
            return false to "Mock/Fake GPS location detected — attendance blocked"
        }
        val (curShiftForRoom, _) = resolveShiftAndDutyDate()
        val (roomBlocked, roomReason) = CompanyRoomGuard.shouldBlockAsCompanyRoomRest(
            appContext, this, location, curShiftForRoom
        )
        if (roomBlocked) {
            resetPresenceSessionForCurrentShift()
            return false to roomReason
        }
        val age = System.currentTimeMillis() - location.time
        val fixElapsedMs = location.elapsedRealtimeNanos / 1_000_000L
        val elapsedAge = android.os.SystemClock.elapsedRealtime() - fixElapsedMs
        val wifiMatched = WifiAnchorHelper.isConnectedToAnchoredWifi(appContext)
        val maxAcc = if (wifiMatched) 220f else 150f

        if (location.accuracy <= 0f || location.accuracy > maxAcc ||
            !location.latitude.isFinite() || !location.longitude.isFinite() ||
            location.latitude !in -90.0..90.0 || location.longitude !in -180.0..180.0) {
            return false to "Location accuracy is insufficient for attendance verification"
        }
        if (age !in -120_000L..120_000L || fixElapsedMs <= 0L || elapsedAge !in 0L..120_000L) {
            return false to "Location fix is stale; waiting for a fresh GPS sample"
        }
        prefs.edit()
            .putString("last_live_lat", location.latitude.toString())
            .putString("last_live_lng", location.longitude.toString())
            .apply()
        val cfg = getConfig()
        if (!cfg.isSet) return false to "Company GPS not set yet"

        // V10.1 Spatial Reinforcement Learning + 5m x 5m Voxel Q-Table + Gate-Seed Drift Correction
        val rlDecision = SpatialReinforcementEngine.observeAndEvaluate(appContext, this, location, wifiMatched)
        val rawDistance = calculateDistanceMeters(location.latitude, location.longitude, cfg.lat, cfg.lng)
        val effDistance = rlDecision.effectiveDistanceToConvergedM
        val inside = rlDecision.insideWorkTopology ||
            (!rlDecision.vetoedByRoomOrNoise && ShiftPolicy.isInsideDutyZone(rawDistance, location.accuracy, cfg.radiusMeters, wifiMatched))

        if (!inside) {
            saveLastRadarCheck(effDistance, false)
            FullShiftLedgerEngine.onWorkerLeftCompanyLocation(appContext, this, effDistance)
            val (reverted, revMsg) = evaluateShortVisitExitReversal(rawDistance, location.time)
            if (reverted) return false to revMsg
            resetPresenceSessionForCurrentShift()
            return false to rlDecision.explanation
        }

        // Clamp effective distance inside cfg.radiusMeters when RL work topology confirms presence
        val clampedEffDist = if (effDistance <= cfg.radiusMeters) effDistance else (cfg.radiusMeters * 0.82f)

        // Upgrade 6: Retroactive Journal Self-Healing
        val (healed, healMsg) = attemptRetroactiveJournalSelfHeal(location.time, clampedEffDist)
        if (healed) return true to healMsg

        return evaluateContinuousPresence(clampedEffDist)
    }

    fun attemptRetroactiveJournalSelfHeal(
        nowMs: Long = System.currentTimeMillis(),
        currentEffectiveDistance: Float = 0f
    ): Pair<Boolean, String> {
        val cfg = getConfig()
        if (!cfg.isSet || currentEffectiveDistance > cfg.radiusMeters) {
            return false to "Not inside zone for self-healing"
        }
        val nowCal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val (shift, dutyDate) = resolveShiftAndDutyDate(nowCal)
        val existing = getRecord(dutyDate)
        val alreadyMarked = (shift == "DAY" && existing?.dayMarked == true) ||
            (shift == "NIGHT" && existing?.nightMarked == true)
        if (alreadyMarked) return false to "Shift already marked"

        val shiftStartMs = runCatching {
            val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(dutyDate) ?: Date(nowMs)
            Calendar.getInstance().apply {
                time = parsed
                if (shift == "DAY") {
                    set(Calendar.HOUR_OF_DAY, 7)
                    set(Calendar.MINUTE, 15)
                } else {
                    set(Calendar.HOUR_OF_DAY, 20)
                    set(Calendar.MINUTE, 0)
                }
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        }.getOrDefault(nowMs - 3 * 3600_000L)

        val earliestEntryMs = runCatching {
            LocalEventJournal(appContext).use { journal ->
                journal.findUnbrokenInZoneEntrySince(shiftStartMs, cfg.radiusMeters)
            }
        }.getOrNull() ?: return false to "No prior unbroken journal entry"

        val continuousMins = (nowMs - earliestEntryMs) / 60_000L
        if (continuousMins >= cfg.dwellMinutes) {
            val entryCal = Calendar.getInstance().apply { timeInMillis = earliestEntryMs }
            return recordAutoArrival(
                cal = entryCal,
                sourceTag = "Journal Self-Healed (${continuousMins}m stay)"
            )
        }
        return false to "Journal continuity ${continuousMins}/${cfg.dwellMinutes}m"
    }

    fun evaluateContinuousPresence(distanceMeters: Float): Pair<Boolean, String> {
        val cfg = getConfig()
        if (!cfg.isSet) return false to "Duty location not configured"

        val inside = distanceMeters <= cfg.radiusMeters
        saveLastRadarCheck(distanceMeters, inside)
        val nowMs = System.currentTimeMillis()
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val (shift, dutyDate) = resolveShiftAndDutyDate()
        val entryKey = "continuous_entry_epoch_${dutyDate}_$shift"
        val elapsedKey = "${entryKey}_elapsed"
        val lastSampleKey = "${entryKey}_last_sample"
        if (!inside) {
            prefs.edit().remove(entryKey).remove(elapsedKey).remove(lastSampleKey).commit()
            val (_, leftMsg) = FullShiftLedgerEngine.onWorkerLeftCompanyLocation(appContext, this, distanceMeters)
            return false to leftMsg
        }

        FullShiftLedgerEngine.finalizeCompletedShiftLedgersIfEligible(appContext, this)
        val (activeShift, activeDutyDate) = FullShiftLedgerEngine.resolveShiftWithFinalWindowPriority(appContext, this)
        val existing = getRecord(activeDutyDate)
        val alreadyMarked = (activeShift == "DAY" && existing?.dayMarked == true && existing.status != "WORKING") ||
            (activeShift == "NIGHT" && existing?.nightMarked == true && existing.status != "WORKING" && existing.status != "WORKING_DOUBLE")
        if (alreadyMarked) return false to "Current shift ($activeShift) already locked (${existing?.status})"

        if (existing?.status == "WORKING" || existing?.status == "WORKING_DOUBLE") {
            val outcome = FullShiftLedgerEngine.recordWorkFloorObservation(
                context = appContext,
                store = this,
                location = null,
                cal = Calendar.getInstance(),
                sourceTag = "12H Continuous Ledger"
            )
            return outcome.committedFinalHajri to outcome.statusText
        }

        val firstSeenMs = prefs.getLong(entryKey, 0L)
        val firstSeenElapsed = prefs.getLong(elapsedKey, 0L)
        val lastSampleElapsed = prefs.getLong(lastSampleKey, 0L)

        val wallGapMs = nowMs - firstSeenMs
        val rebootedMidDwell = firstSeenMs > 0L && nowElapsed < firstSeenElapsed &&
            wallGapMs in 1_000L..(45 * 60 * 1000L) && GuardianEngine.clockIntegrityOk(appContext)

        if (firstSeenMs == 0L || firstSeenElapsed == 0L ||
            (!rebootedMidDwell && lastSampleElapsed > 0L && nowElapsed - lastSampleElapsed > 45 * 60 * 1000L) ||
            (!rebootedMidDwell && nowElapsed < firstSeenElapsed)) {
            prefs.edit()
                .putLong(entryKey, nowMs)
                .putLong(elapsedKey, nowElapsed)
                .putLong(lastSampleKey, nowElapsed)
                .apply()
            return false to "Presence verification started for $shift Shift"
        }

        if (!rebootedMidDwell && nowElapsed <= lastSampleElapsed && wallGapMs < cfg.dwellMinutes * 60_000L) {
            return false to "Waiting for a fresh location sample"
        }
        prefs.edit().putLong(lastSampleKey, nowElapsed).apply()
        val elapsedMinutes = if (rebootedMidDwell) {
            wallGapMs / 60_000L
        } else {
            maxOf((nowElapsed - firstSeenElapsed) / 60_000L, if (GuardianEngine.clockIntegrityOk(appContext)) wallGapMs / 60_000L else 0L)
        }
        if (elapsedMinutes >= cfg.dwellMinutes) {
            return recordAutoArrival(Calendar.getInstance(), sourceTag = "Zero-Fail Dwell ${cfg.dwellMinutes}m")
        }
        return false to "Dwell in progress: ${elapsedMinutes}/${cfg.dwellMinutes} min"
    }

    fun primeEntrySessionFromGeofence(eventTimeMs: Long, effectiveDistanceMeters: Float) {
        val cfg = getConfig()
        if (!cfg.isSet || effectiveDistanceMeters > cfg.radiusMeters) return
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val (shift, dutyDate) = resolveShiftAndDutyDate(
            Calendar.getInstance().apply { timeInMillis = eventTimeMs }
        )
        val entryKey = "continuous_entry_epoch_${dutyDate}_$shift"
        val elapsedKey = "${entryKey}_elapsed"
        val lastSampleKey = "${entryKey}_last_sample"
        if (prefs.getLong(entryKey, 0L) == 0L) {
            prefs.edit()
                .putLong(entryKey, eventTimeMs)
                .putLong(elapsedKey, nowElapsed)
                .putLong(lastSampleKey, nowElapsed)
                .apply()
        }
    }

    fun resetPresenceSessionForCurrentShift() {
        val (shift, dutyDate) = resolveShiftAndDutyDate()
        val entryKey = "continuous_entry_epoch_${dutyDate}_$shift"
        prefs.edit()
            .remove(entryKey)
            .remove("${entryKey}_elapsed")
            .remove("${entryKey}_last_sample")
            .commit()
    }

    fun markAutoAbsent(dateStr: String): Boolean {
        FullShiftLedgerEngine.finalizeCompletedShiftLedgersIfEligible(appContext, this)
        return synchronized(RECORD_LOCK) {
            if (getRecord(dateStr) != null) return@synchronized false
            saveRecord(
                HajriRecord(
                    date = dateStr,
                    dayMarked = false,
                    dayTime = "",
                    nightMarked = false,
                    nightTime = "",
                    status = "ABSENT",
                    note = "Auto Absent (No Day/Night Duty Entry)"
                )
            )
            true
        }
    }

    private fun saveRecord(rec: HajriRecord) {
        database.save(rec)
        PermanentHajriVault.backupAsync(appContext)
        FirebaseSyncManager.get(appContext).syncRecord(rec)
    }

    fun getRecord(dateStr: String): HajriRecord? {
        database.get(dateStr)?.let { return it }
        if (prefs.getBoolean("v5_sqlite_migrated", false)) return null
        return try {
            val root = JSONObject(prefs.getString("records_json", "{}") ?: "{}")
            val obj = root.optJSONObject(dateStr) ?: return null
            HajriRecord(
                date = dateStr,
                dayMarked = obj.optBoolean("dayMarked", false),
                dayTime = obj.optString("dayTime", ""),
                nightMarked = obj.optBoolean("nightMarked", false),
                nightTime = obj.optString("nightTime", ""),
                status = obj.optString("status", ""),
                note = obj.optString("note", "")
            )
        } catch (_: Exception) {
            null
        }
    }

    fun getMonthRecords(year: Int, monthZeroBased: Int): Map<String, HajriRecord> {
        val prefix = String.format(Locale.US, "%04d-%02d-", year, monthZeroBased + 1)
        val map = database.getMonth(prefix).toMutableMap()
        if (!prefs.getBoolean("v5_sqlite_migrated", false)) {
            try {
                val root = JSONObject(prefs.getString("records_json", "{}") ?: "{}")
                val keys = root.keys()
                while (keys.hasNext()) {
                    val date = keys.next()
                    if (date.startsWith(prefix) && !map.containsKey(date)) {
                        getRecord(date)?.let { map[date] = it }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return map
    }

    /**
     * V12.0 Verified Gate TAP IN: Locks shift IN time and marks status as WORKING (or WORKING_DOUBLE).
     */
    fun recordVerifiedGatePunchIn(
        shift: String,
        dutyDate: String,
        distanceMeters: Float
    ): Pair<Boolean, String> = synchronized(RECORD_LOCK) {
        val nowStr = nowTimeStr()
        val existing = getRecord(dutyDate)
        val hasOtherShiftLocked = (shift == "NIGHT" && existing?.dayMarked == true) ||
            (shift == "DAY" && existing?.nightMarked == true)
        val newStatus = if (hasOtherShiftLocked) "WORKING_DOUBLE" else "WORKING"
        val dayMarked = existing?.dayMarked ?: false
        val nightMarked = existing?.nightMarked ?: false
        val dayTime = if (shift == "DAY") nowStr else (existing?.dayTime ?: "")
        val nightTime = if (shift == "NIGHT") nowStr else (existing?.nightTime ?: "")
        val note = "Verified TAP IN ($shift) at $nowStr (${distanceMeters.toInt()}m) · Tap OUT at shift end"
        saveRecord(
            HajriRecord(
                date = dutyDate,
                dayMarked = dayMarked,
                dayTime = dayTime,
                nightMarked = nightMarked,
                nightTime = nightTime,
                status = newStatus,
                note = note
            )
        )
        saveLastRadarCheck(distanceMeters, true)
        true to "Shift IN locked at $nowStr — Have a safe shift!"
    }

    /**
     * V12.0 Verified Gate TAP OUT: Commits 100% verified PRESENT (P) or DOUBLE (PP) after all 4 Anti-Lie checks pass.
     */
    fun recordVerifiedGatePunchOut(
        shift: String,
        dutyDate: String,
        distanceMeters: Float
    ): Pair<Boolean, String> = synchronized(RECORD_LOCK) {
        val nowStr = nowTimeStr()
        val existing = getRecord(dutyDate)
        val dayMarked = if (shift == "DAY") true else (existing?.dayMarked ?: false)
        val nightMarked = if (shift == "NIGHT") true else (existing?.nightMarked ?: false)
        val newStatus = if (dayMarked && nightMarked) "DOUBLE" else "PRESENT"
        val dayTime = if (shift == "DAY") {
            val prevIn = existing?.dayTime?.takeIf { it.isNotBlank() } ?: nowStr
            "$prevIn → $nowStr"
        } else (existing?.dayTime ?: "")
        val nightTime = if (shift == "NIGHT") {
            val prevIn = existing?.nightTime?.takeIf { it.isNotBlank() } ?: nowStr
            "$prevIn → $nowStr"
        } else (existing?.nightTime ?: "")
        val code = if (newStatus == "DOUBLE") "PP" else "P"
        val note = "Verified TAP OUT ($shift) at $nowStr (${distanceMeters.toInt()}m) · 100% Anti-Lie Locked [$code]"
        saveRecord(
            HajriRecord(
                date = dutyDate,
                dayMarked = dayMarked,
                dayTime = dayTime,
                nightMarked = nightMarked,
                nightTime = nightTime,
                status = newStatus,
                note = note
            )
        )
        saveLastRadarCheck(distanceMeters, true)
        true to "Hajri [$code] 100% Locked at $nowStr!"
    }
}
