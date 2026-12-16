package com.autohajri.tracker

import android.content.Context
import android.location.Location
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.max

data class ShiftLedgerOutcome(
    val committedFinalHajri: Boolean,
    val isWorkingInProgress: Boolean,
    val displayBadge: String,
    val statusText: String
)

object FullShiftLedgerEngine {

    private const val PREFS_NAME = "auto_hajri_full_shift_ledger_v102"

    const val SHIFT_TOTAL_MINUTES = 720
    const val FINAL_COMMIT_REMAINING_MINUTES = 40
    const val REQUIRED_SPAN_MINUTES_FOR_COMMIT = 640
    const val PROTECTED_FOOD_BREAK_MINUTES = 120
    const val HANDOVER_BLACKOUT_MINUTES_FOR_DOUBLE = 42

    /**
     * Resolves (shift, dutyDate) while ensuring:
     * 1. Between 07:15 AM and 08:04 AM, if yesterday's NIGHT shift has an active ledger,
     *    finalize yesterday's NIGHT shift first.
     * 2. Between 07:15 AM and 08:42 AM, if the worker JUST completed yesterday's NIGHT shift,
     *    treat 07:15-08:42 AM as Night-Shift Exit/Pack-Up buffer so 07:51 AM never starts a false new DAY Shift ⏳!
     */
    fun resolveShiftWithFinalWindowPriority(
        context: Context,
        store: AttendanceStore,
        cal: Calendar = Calendar.getInstance()
    ): Pair<String, String> {
        val h = cal.get(Calendar.HOUR_OF_DAY)
        val m = cal.get(Calendar.MINUTE)
        val totalMins = h * 60 + m

        if (totalMins in (7 * 60 + 15)..(8 * 60 + 4)) {
            val yestCal = (cal.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, -1) }
            val yestDate = store.formatDate(yestCal)
            val yestRec = store.getRecord(yestDate)
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val nightLedgerRaw = prefs.getString("ledger_${yestDate}_NIGHT", null)
            val nightInProgress = yestRec?.status == "WORKING" || yestRec?.status == "WORKING_DOUBLE" ||
                (!nightLedgerRaw.isNullOrBlank() && yestRec?.nightMarked != true)
            if (nightInProgress) {
                return "NIGHT" to yestDate
            }
        }
        return store.resolveShiftAndDutyDate(cal)
    }

    fun isInFinal40MinuteCommitWindow(shift: String, cal: Calendar = Calendar.getInstance()): Boolean {
        val mins = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return if (shift == "DAY") {
            mins in (19 * 60 + 20)..(20 * 60 + 10)
        } else {
            mins in (7 * 60 + 20)..(8 * 60 + 10)
        }
    }

    fun minutesRemainingInShift(shift: String, cal: Calendar = Calendar.getInstance()): Int {
        val mins = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return if (shift == "DAY") {
            (20 * 60 - mins).coerceAtLeast(0)
        } else {
            if (mins >= 20 * 60) {
                ((24 * 60 - mins) + 8 * 60).coerceAtLeast(0)
            } else {
                (8 * 60 - mins).coerceAtLeast(0)
            }
        }
    }

    /**
     * V10.5: When the worker leaves the company location (!inside), immediately stop dwelling
     * and remove any uncommitted "WORKING" (⏳) or tentative "WORKING_DOUBLE" (P⏳) sign from the calendar!
     * (Earlier work slots remain saved in the background ledger so if they return from a lunch/tea break,
     * their hours resume when they re-enter the company gate!)
     */
    fun onWorkerLeftCompanyLocation(
        context: Context,
        store: AttendanceStore,
        distanceMeters: Float,
        cal: Calendar = Calendar.getInstance()
    ): Pair<Boolean, String> {
        val appCtx = context.applicationContext
        store.resetPresenceSessionForCurrentShift()
        val (_, dutyDate) = store.resolveShiftAndDutyDate(cal)
        val todayStr = store.formatDate(cal)

        var cleared = false
        for (dStr in listOf(dutyDate, todayStr).distinct()) {
            val rec = store.getRecord(dStr) ?: continue
            if (rec.status == "WORKING") {
                store.clearUnfinishedWorkingRecord(dStr)
                cleared = true
            } else if (rec.status == "WORKING_DOUBLE") {
                store.restoreSingleShiftFromCancelledDouble(dStr)
                cleared = true
            }
        }
        AutoHajriForegroundService.syncLiveNotification(appCtx)
        val msg = "Outside Company (${distanceMeters.toInt()}m) · Dwelling Stopped · Gate ke andar aate hi fir se activate hoga"
        return cleared to msg
    }

    /**
     * V10.5 Auto-Downgrade False PP -> P (Fixes Mulayam Yadav 1000135221.png case automatically):
     * Even if "DOUBLE" (PP) was already marked earlier (e.g. at 08:32 PM by an older version),
     * if during night/early morning audit the worker has Silicon Shift Steps < 100 (e.g. 0 steps)
     * AND is in ROOM/REST CLUSTER (sleeping in company room), automatically downgrade PP -> P
     * and lock their current sleeping coordinates as their Company Room Pin!
     */
    fun auditAndDowngradeFalseDoubleDutyIfSleepingInRoom(
        context: Context,
        store: AttendanceStore,
        location: Location?,
        env: EnvironmentAuditResult,
        oob: OutOfBoxAudit,
        cal: Calendar = Calendar.getInstance()
    ): Boolean {
        val appCtx = context.applicationContext
        val h = cal.get(Calendar.HOUR_OF_DAY)
        val (shift, dutyDate) = store.resolveShiftAndDutyDate(cal)
        val yestCal = (cal.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, -1) }
        val yestDate = store.formatDate(yestCal)

        val isRoomSleepDetected = !env.isWorkFloorConfirmed ||
            env.darkRoomVeto ||
            oob.isSiliconStepSleepingRoom ||
            oob.isRadioWallShadowInRoom ||
            (oob.shiftStepDelta < 100 && env.score <= 55)

        if (!isRoomSleepDetected) return false

        // Auto-lock sleeping room coordinates if between 11 PM and 6:30 AM with < 40 steps
        if ((h >= 23 || h in 0..6) && oob.shiftStepDelta < 40 && location != null && location.accuracy <= 65f) {
            val cfg = store.getConfig()
            val distFromFloor = if (cfg.isSet) {
                store.calculateDistanceMeters(location.latitude, location.longitude, cfg.lat, cfg.lng)
            } else 60f
            if (distFromFloor in 18f..250f) {
                val roomCfg = CompanyRoomGuard.getConfig(appCtx)
                if (!roomCfg.hasRoomPin) {
                    CompanyRoomGuard.saveRoomPin(appCtx, location.latitude, location.longitude, 26f)
                }
            }
        }

        // Check both current dutyDate and yesterday's dutyDate for a false DOUBLE (PP) with < 100 night steps
        for (targetDate in listOf(dutyDate, yestDate).distinct()) {
            val rec = store.getRecord(targetDate) ?: continue
            if (rec.status == "DOUBLE" || rec.status == "WORKING_DOUBLE") {
                val nightSteps = OutOfBoxTruthEngine.getShiftSteps(appCtx, targetDate, "NIGHT")
                if (nightSteps < 100 && isRoomSleepDetected && (shift == "NIGHT" || h in 0..9)) {
                    store.downgradeFalseDoubleToSingleDayPresent(
                        dutyDate = targetDate,
                        reason = "Auto-Corrected False PP ➔ P (Room Sleep Detected: $nightSteps steps, AI ${env.score}/100)"
                    )
                    AutoHajriForegroundService.syncLiveNotification(appCtx)
                    return true
                }
            }
        }
        return false
    }

    fun recordWorkFloorObservation(
        context: Context,
        store: AttendanceStore,
        location: Location?,
        cal: Calendar = Calendar.getInstance(),
        sourceTag: String = "12H Ledger"
    ): ShiftLedgerOutcome {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rules = OutOfBoxTruthEngine.getLiveRules(appCtx)

        finalizeCompletedShiftLedgersIfEligible(appCtx, store, cal)

        val (shift, dutyDate) = resolveShiftWithFinalWindowPriority(appCtx, store, cal)
        val existing = store.getRecord(dutyDate)

        // Check if worker just finished yesterday's Night Shift and is in the 07:15 AM - 08:42 AM morning exit buffer (1000135253.png fix!)
        val h = cal.get(Calendar.HOUR_OF_DAY)
        val m = cal.get(Calendar.MINUTE)
        val totalMinsOfDay = h * 60 + m
        if (shift == "DAY" && totalMinsOfDay in (7 * 60 + 15)..(8 * 60 + rules.handoverBlackoutMins)) {
            val yestCal = (cal.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, -1) }
            val yestDate = store.formatDate(yestCal)
            val yestRec = store.getRecord(yestDate)
            val workedLastNight = yestRec?.nightMarked == true ||
                !prefs.getString("ledger_${yestDate}_NIGHT", null).isNullOrBlank()
            if (workedLastNight) {
                return ShiftLedgerOutcome(
                    committedFinalHajri = false,
                    isWorkingInProgress = false,
                    displayBadge = "·",
                    statusText = "Night Shift Exit Buffer (07:15–08:42 AM) · Waiting to see if worker stays for Day Shift"
                )
            }
        }

        val env = WorkEnvironmentClassifier.analyzeEnvironment(appCtx, store, location)
        val oob = OutOfBoxTruthEngine.sampleAndEvaluate(appCtx, dutyDate, shift, env)

        // Run False-PP Auto-Downgrade audit first!
        if (auditAndDowngradeFalseDoubleDutyIfSleepingInRoom(appCtx, store, location, env, oob, cal)) {
            return ShiftLedgerOutcome(
                committedFinalHajri = false,
                isWorkingInProgress = false,
                displayBadge = "P",
                statusText = "Room Sleep Detected (${oob.shiftStepDelta} steps) · False PP Auto-Corrected to Single P"
            )
        }

        val refreshedExisting = store.getRecord(dutyDate)
        if (shift == "DAY" && refreshedExisting?.dayMarked == true && refreshedExisting.status != "WORKING") {
            return ShiftLedgerOutcome(false, false, if (refreshedExisting.status == "DOUBLE") "PP" else "P", "Day Shift already locked (${refreshedExisting.dayTime})")
        }
        if (shift == "NIGHT" && refreshedExisting?.nightMarked == true && refreshedExisting.status != "WORKING" && refreshedExisting.status != "WORKING_DOUBLE") {
            return ShiftLedgerOutcome(false, false, if (refreshedExisting.status == "DOUBLE") "PP" else "P", "Night Shift already locked (${refreshedExisting.nightTime})")
        }

        val isSecondShiftForDouble = (shift == "NIGHT" && refreshedExisting?.dayMarked == true) ||
            (shift == "DAY" && refreshedExisting?.nightMarked == true)

        val nowMs = cal.timeInMillis
        val remMins = minutesRemainingInShift(shift, cal)
        val elapsedInShiftWindow = (SHIFT_TOTAL_MINUTES - remMins).coerceIn(0, SHIFT_TOTAL_MINUTES)

        // Rule 1: 42-Minute Shift-Handover Blackout for Double Duty (PP)
        if (isSecondShiftForDouble && elapsedInShiftWindow < rules.handoverBlackoutMins) {
            return ShiftLedgerOutcome(
                committedFinalHajri = false,
                isWorkingInProgress = false,
                displayBadge = "P",
                statusText = "Shift Handover Buffer (${elapsedInShiftWindow}/${rules.handoverBlackoutMins}m) · Preventing False PP"
            )
        }

        val wifiMatched = WifiAnchorHelper.isConnectedToAnchoredWifi(appCtx) || oob.isSwarmFloorConfirmed
        val rlDec = if (location != null) {
            SpatialReinforcementEngine.observeAndEvaluate(appCtx, store, location, wifiMatched)
        } else null

        val isRoomSleepOrRest = env.darkRoomVeto ||
            oob.isSiliconStepSleepingRoom ||
            (oob.isRadioWallShadowInRoom && !oob.isSiliconStepActiveWork) ||
            (rlDec?.cellZoneType == "COMPANY_ROOM" && !env.isWorkFloorConfirmed && !oob.isSiliconStepActiveWork) ||
            (!env.isWorkFloorConfirmed && oob.shiftStepDelta < 45 && !wifiMatched) ||
            (isSecondShiftForDouble && (env.score < 56 || oob.shiftStepDelta < 30) && !wifiMatched)

        val key = "ledger_${dutyDate}_$shift"
        val ledger = loadOrInitLedger(prefs, key, shift, dutyDate, nowMs, isRoomSleepOrRest)

        val slotIndex = (elapsedInShiftWindow / 30).coerceIn(0, 23)
        val slotsObj = ledger.optJSONObject("slots") ?: JSONObject()

        if (isRoomSleepOrRest) {
            slotsObj.put(slotIndex.toString(), "ROOM_REST")
            ledger.put("roomRestSamples", ledger.optInt("roomRestSamples", 0) + 1)
            ledger.put("lastSampleMs", nowMs)
            ledger.put("slots", slotsObj)
            saveLedger(prefs, key, ledger)

            if (refreshedExisting?.status == "WORKING_DOUBLE") {
                store.restoreSingleShiftFromCancelledDouble(dutyDate)
            } else if (refreshedExisting?.status == "WORKING") {
                store.clearUnfinishedWorkingRecord(dutyDate)
            }
            AutoHajriForegroundService.syncLiveNotification(appCtx)
            return ShiftLedgerOutcome(
                committedFinalHajri = false,
                isWorkingInProgress = false,
                displayBadge = if (isSecondShiftForDouble) "P" else "🏠",
                statusText = "Company Room / Rest State (${oob.shiftStepDelta} steps, AI ${env.score}/100) · Dwelling Paused"
            )
        }

        // Valid Work-Floor sample!
        if (ledger.optLong("firstWorkFloorMs", 0L) == 0L) {
            ledger.put("firstWorkFloorMs", nowMs)
            ledger.put("firstWorkTimeStr", store.nowTimeStr(cal))
        }
        slotsObj.put(slotIndex.toString(), "WORK")
        ledger.put("workSamples", ledger.optInt("workSamples", 0) + 1)
        ledger.put("lastWorkFloorMs", nowMs)
        ledger.put("lastSampleMs", nowMs)
        ledger.put("slots", slotsObj)
        saveLedger(prefs, key, ledger)

        val firstWorkMs = ledger.optLong("firstWorkFloorMs", nowMs)
        val firstWorkTimeStr = ledger.optString("firstWorkTimeStr", store.nowTimeStr(cal))
        val spanMinutes = ((nowMs - firstWorkMs) / 60_000L).toInt().coerceAtLeast(15)
        val workSlots = countSlotsOfType(slotsObj, "WORK")
        val roomSlots = countSlotsOfType(slotsObj, "ROOM_REST")

        val inFinal40MinWindow = isInFinal40MinuteCommitWindow(shift, cal) || remMins <= rules.finalCommitRemainingMins
        val effectiveDutyMinutes = spanMinutes + (if (isSecondShiftForDouble) rules.protectedFoodBreakMins else 45)
        val roomDominated = isSecondShiftForDouble && (roomSlots >= workSlots || oob.shiftStepDelta < rules.minDoubleDutySteps)

        if (inFinal40MinWindow && !roomDominated) {
            val minRequiredForCommit = if (isSecondShiftForDouble) 520 else 480
            val stepVerifiedAcrossDoze = oob.isSiliconStepActiveWork && spanMinutes >= 360
            if (effectiveDutyMinutes >= minRequiredForCommit || workSlots >= 8 || stepVerifiedAcrossDoze) {
                ledger.put("committed", true)
                saveLedger(prefs, key, ledger)
                val hoursStr = String.format(Locale.US, "%.1fh", (spanMinutes.coerceAtLeast(640)) / 60.0)
                val (committed, msg) = store.commitFinalVerifiedShift(
                    dutyDate = dutyDate,
                    shift = shift,
                    checkInTimeStr = firstWorkTimeStr,
                    cal = cal,
                    sourceTag = "12H Full-Shift Verified ($hoursStr · ${oob.shiftStepDelta} Steps)"
                )
                AutoHajriForegroundService.syncLiveNotification(appCtx)
                val finalRec = store.getRecord(dutyDate)
                val badge = when (finalRec?.status) {
                    "DOUBLE" -> "PP"
                    "SHIFT_CHANGE" -> "P⇄"
                    else -> "P"
                }
                return ShiftLedgerOutcome(
                    committedFinalHajri = committed,
                    isWorkingInProgress = false,
                    displayBadge = badge,
                    statusText = msg
                )
            }
        }

        val workedHrs = spanMinutes / 60
        val workedMinsRem = spanMinutes % 60
        val commitClockStr = if (shift == "DAY") "07:20 PM" else "07:20 AM"
        val progressNote = if (isSecondShiftForDouble) {
            "Working Double Duty... (${workedHrs}h ${workedMinsRem}m · ${oob.shiftStepDelta} steps) · PP locks at $commitClockStr"
        } else {
            "Working $shift Shift... (${workedHrs}h ${workedMinsRem}m / 11h 20m) · P locks at $commitClockStr"
        }

        store.saveWorkingInProgressState(
            dutyDate = dutyDate,
            shift = shift,
            checkInTimeStr = firstWorkTimeStr,
            isDoubleInProgress = isSecondShiftForDouble,
            progressNote = progressNote
        )
        AutoHajriForegroundService.syncLiveNotification(appCtx)

        return ShiftLedgerOutcome(
            committedFinalHajri = false,
            isWorkingInProgress = true,
            displayBadge = if (isSecondShiftForDouble) "P⏳" else "⏳",
            statusText = progressNote
        )
    }

    fun finalizeCompletedShiftLedgersIfEligible(
        context: Context,
        store: AttendanceStore,
        nowCal: Calendar = Calendar.getInstance()
    ) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val nowMs = nowCal.timeInMillis

        val todayStr = store.formatDate(nowCal)
        val yestCal = (nowCal.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, -1) }
        val yestStr = store.formatDate(yestCal)

        for (dStr in listOf(yestStr, todayStr)) {
            val rec = store.getRecord(dStr) ?: continue
            if (rec.status != "WORKING" && rec.status != "WORKING_DOUBLE") continue

            for (sh in listOf("DAY", "NIGHT")) {
                val key = "ledger_${dStr}_$sh"
                val raw = prefs.getString(key, null) ?: continue
                val ledger = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                if (ledger.optBoolean("committed", false)) continue

                val shiftEndMs = computeShiftEndEpochMs(dStr, sh)
                val final40StartMs = shiftEndMs - (FINAL_COMMIT_REMAINING_MINUTES * 60_000L)
                if (nowMs < final40StartMs) continue

                val firstWorkMs = ledger.optLong("firstWorkFloorMs", 0L)
                val lastWorkMs = ledger.optLong("lastWorkFloorMs", 0L)
                val slotsObj = ledger.optJSONObject("slots") ?: JSONObject()
                val workSlots = countSlotsOfType(slotsObj, "WORK")
                val roomSlots = countSlotsOfType(slotsObj, "ROOM_REST")
                val isDouble = rec.status == "WORKING_DOUBLE" || (sh == "NIGHT" && rec.dayMarked)

                val stayedNearEnd = lastWorkMs >= (shiftEndMs - 110L * 60_000L)
                val spanMins = if (firstWorkMs > 0L && lastWorkMs >= firstWorkMs) {
                    ((lastWorkMs - firstWorkMs) / 60_000L).toInt()
                } else 0
                val effMins = spanMins + (if (isDouble) PROTECTED_FOOD_BREAK_MINUTES else 60)
                val shiftSteps = OutOfBoxTruthEngine.getShiftSteps(appCtx, dStr, sh)
                val minSteps = OutOfBoxTruthEngine.getLiveRules(appCtx).minDoubleDutySteps
                val roomDominated = isDouble && (roomSlots >= workSlots || shiftSteps < minSteps)
                val stepBridgeOk = shiftSteps >= minSteps && stayedNearEnd

                if (!roomDominated && ((stayedNearEnd && effMins >= 460) || workSlots >= 8 || stepBridgeOk)) {
                    ledger.put("committed", true)
                    saveLedger(prefs, key, ledger)
                    val firstTimeStr = ledger.optString("firstWorkTimeStr", if (sh == "DAY") "08:05 AM" else "08:15 PM")
                    store.commitFinalVerifiedShift(
                        dutyDate = dStr,
                        shift = sh,
                        checkInTimeStr = firstTimeStr,
                        cal = nowCal,
                        sourceTag = "12H Full-Shift Auto-Finalized"
                    )
                } else if (nowMs > shiftEndMs + 15L * 60_000L) {
                    if (rec.status == "WORKING_DOUBLE") {
                        store.restoreSingleShiftFromCancelledDouble(dStr)
                    } else if (rec.status == "WORKING") {
                        store.clearUnfinishedWorkingRecord(dStr)
                    }
                    ledger.put("committed", true)
                    saveLedger(prefs, key, ledger)
                }
            }
        }
    }

    private fun computeShiftEndEpochMs(dutyDate: String, shift: String): Long {
        return runCatching {
            val parsed = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(dutyDate) ?: Date()
            Calendar.getInstance().apply {
                time = parsed
                if (shift == "DAY") {
                    set(Calendar.HOUR_OF_DAY, 20)
                    set(Calendar.MINUTE, 0)
                } else {
                    add(Calendar.DAY_OF_MONTH, 1)
                    set(Calendar.HOUR_OF_DAY, 8)
                    set(Calendar.MINUTE, 0)
                }
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        }.getOrDefault(System.currentTimeMillis())
    }

    private fun countSlotsOfType(slotsObj: JSONObject, targetType: String): Int {
        var c = 0
        val keys = slotsObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (slotsObj.optString(k, "") == targetType) c++
        }
        return c
    }

    private fun loadOrInitLedger(
        prefs: android.content.SharedPreferences,
        key: String,
        shift: String,
        dutyDate: String,
        nowMs: Long,
        isRoomRest: Boolean
    ): JSONObject {
        val raw = prefs.getString(key, null)
        if (!raw.isNullOrBlank()) {
            runCatching { return JSONObject(raw) }
        }
        return JSONObject().apply {
            put("shift", shift)
            put("dutyDate", dutyDate)
            put("createdAtMs", nowMs)
            put("firstWorkFloorMs", if (isRoomRest) 0L else nowMs)
            put("lastWorkFloorMs", if (isRoomRest) 0L else nowMs)
            put("workSamples", 0)
            put("roomRestSamples", 0)
            put("committed", false)
            put("slots", JSONObject())
        }
    }

    private fun saveLedger(prefs: android.content.SharedPreferences, key: String, obj: JSONObject) {
        prefs.edit().putString(key, obj.toString()).apply()
    }
}
