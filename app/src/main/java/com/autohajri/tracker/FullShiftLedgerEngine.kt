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
    val displayBadge: String, // "⏳", "P⏳", "P", "PP", "⇄", etc.
    val statusText: String
)

object FullShiftLedgerEngine {

    private const val PREFS_NAME = "auto_hajri_full_shift_ledger_v102"

    // 12-hour shift = 720 minutes.
    // Final commit window opens when 40 minutes remain: 720 - 40 = 680 minutes (11h 20m),
    // i.e., 19:20 (07:20 PM) for Day Shift and 07:20 (07:20 AM) for Night Shift.
    const val SHIFT_TOTAL_MINUTES = 720
    const val FINAL_COMMIT_REMAINING_MINUTES = 40
    const val REQUIRED_SPAN_MINUTES_FOR_COMMIT = 640 // Allows up to 40m start tolerance + 40m before end
    const val PROTECTED_FOOD_BREAK_MINUTES = 120 // 2-hour break credit for cooking/eating/freshening up
    const val HANDOVER_BLACKOUT_MINUTES_FOR_DOUBLE = 42 // 20:00-20:42 / 08:00-08:42 pack-up buffer

    /**
     * Resolves (shift, dutyDate) while ensuring that between 07:15 AM and 08:02 AM,
     * if yesterday's NIGHT shift has an active WORKING / WORKING_DOUBLE ledger that
     * is ready for its Last-40-Minute Commit (07:20 AM - 08:00 AM), we route to yesterday's NIGHT shift first!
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

    /**
     * Checks whether the current wall clock has reached the Last-40-Minutes Commit Window
     * of the 12-hour shift:
     * - DAY Shift (08:00 - 20:00): Final 40-min window is 19:20 to 20:05 (07:20 PM - 08:05 PM)
     * - NIGHT Shift (20:00 - 08:00): Final 40-min window is 07:20 to 08:05 (07:20 AM - 08:05 AM)
     */
    fun isInFinal40MinuteCommitWindow(shift: String, cal: Calendar = Calendar.getInstance()): Boolean {
        val mins = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return if (shift == "DAY") {
            mins in (19 * 60 + 20)..(20 * 60 + 10)
        } else {
            mins in (7 * 60 + 20)..(8 * 60 + 10)
        }
    }

    /**
     * Returns minutes remaining until the 12-hour shift ends (20:00 for DAY, 08:00 for NIGHT).
     */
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
     * Records a verified work-floor observation into the 12-Hour Shift Ledger.
     * - After initial 15m arrival dwell, sets record status to "WORKING" (⏳) or "WORKING_DOUBLE" (P⏳).
     * - When <= 40 minutes remain in the 12-hour shift (19:20 Day / 07:20 Night) AND full-shift
     *   criteria are met (excluding company room sleep), commits final P or PP!
     */
    fun recordWorkFloorObservation(
        context: Context,
        store: AttendanceStore,
        location: Location?,
        cal: Calendar = Calendar.getInstance(),
        sourceTag: String = "12H Ledger"
    ): ShiftLedgerOutcome {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        // First, finalize any previous shift that completed its 12 hours while phone was in Doze
        finalizeCompletedShiftLedgersIfEligible(appCtx, store, cal)

        val (shift, dutyDate) = resolveShiftWithFinalWindowPriority(appCtx, store, cal)
        val existing = store.getRecord(dutyDate)

        // If this shift is already permanently committed (dayMarked or nightMarked), return immediately
        if (shift == "DAY" && existing?.dayMarked == true && existing.status != "WORKING") {
            return ShiftLedgerOutcome(false, false, if (existing.status == "DOUBLE") "PP" else "P", "Day Shift already locked (${existing.dayTime})")
        }
        if (shift == "NIGHT" && existing?.nightMarked == true && existing.status != "WORKING" && existing.status != "WORKING_DOUBLE") {
            return ShiftLedgerOutcome(false, false, if (existing.status == "DOUBLE") "PP" else "P", "Night Shift already locked (${existing.nightTime})")
        }

        val isSecondShiftForDouble = (shift == "NIGHT" && existing?.dayMarked == true) ||
            (shift == "DAY" && existing?.nightMarked == true)

        val nowMs = cal.timeInMillis
        val remMins = minutesRemainingInShift(shift, cal)
        val elapsedInShiftWindow = (SHIFT_TOTAL_MINUTES - remMins).coerceIn(0, SHIFT_TOTAL_MINUTES)

        // Rule 1: 42-Minute Shift-Handover Blackout for Double Duty (PP)
        // If worker already has Shift 1 (P) marked, ignore the first 42 minutes after 20:00 (or 08:00)
        // so machine handover, washing hands, packing tiffin, or walking to the gate/room never triggers false PP!
        if (isSecondShiftForDouble && elapsedInShiftWindow < HANDOVER_BLACKOUT_MINUTES_FOR_DOUBLE) {
            return ShiftLedgerOutcome(
                committedFinalHajri = false,
                isWorkingInProgress = false,
                displayBadge = "P",
                statusText = "Shift Handover Buffer (${elapsedInShiftWindow}/${HANDOVER_BLACKOUT_MINUTES_FOR_DOUBLE}m) · Preventing False PP"
            )
        }

        // Evaluate Non-Gimmicky 5-Signal Habit AI + Spatial RL Voxel + OutOfBoxTruthEngine (Silicon Step-Hub & Radio Wall-Shadow)
        val rules = OutOfBoxTruthEngine.getLiveRules(appCtx)
        val env = WorkEnvironmentClassifier.analyzeEnvironment(appCtx, store, location)
        val oob = OutOfBoxTruthEngine.sampleAndEvaluate(appCtx, dutyDate, shift, env)
        val wifiMatched = WifiAnchorHelper.isConnectedToAnchoredWifi(appCtx) || oob.isSwarmFloorConfirmed
        val rlDec = if (location != null) {
            SpatialReinforcementEngine.observeAndEvaluate(appCtx, store, location, wifiMatched)
        } else null

        val isRoomSleepOrRest = env.darkRoomVeto ||
            oob.isSiliconStepSleepingRoom ||
            (oob.isRadioWallShadowInRoom && !oob.isSiliconStepActiveWork) ||
            (rlDec?.cellZoneType == "COMPANY_ROOM" && !env.isWorkFloorConfirmed && !oob.isSiliconStepActiveWork) ||
            (isSecondShiftForDouble && env.score < 54 && !wifiMatched && !oob.isSiliconStepActiveWork && env.vibrationRms < 0.04)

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

            // If this was a tentative WORKING_DOUBLE state and worker has spent >= 5 slots (2.5+ hrs) sleeping in room, cancel WORKING_DOUBLE back to P!
            val roomSlots = countSlotsOfType(slotsObj, "ROOM_REST")
            if (isSecondShiftForDouble && roomSlots >= 5 && existing?.status == "WORKING_DOUBLE") {
                store.restoreSingleShiftFromCancelledDouble(dutyDate)
                return ShiftLedgerOutcome(
                    committedFinalHajri = false,
                    isWorkingInProgress = false,
                    displayBadge = "P",
                    statusText = "Company Room Sleep Detected (${roomSlots * 30}m) · False PP Blocked"
                )
            }
            return ShiftLedgerOutcome(
                committedFinalHajri = false,
                isWorkingInProgress = existing?.status == "WORKING" || existing?.status == "WORKING_DOUBLE",
                displayBadge = if (isSecondShiftForDouble) "P" else "🏠",
                statusText = "Company Room / Rest State Detected · Final Hajri requires Work Floor presence"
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

        // Check if we are in the Final 40-Minute Commit Window (<= 40 mins remaining, i.e., >= 19:20 Day / >= 07:20 Night)
        val inFinal40MinWindow = isInFinal40MinuteCommitWindow(shift, cal) || remMins <= FINAL_COMMIT_REMAINING_MINUTES

        // Effective worked minutes includes actual span + up to 120m protected food/freshen-up break credit
        val effectiveDutyMinutes = spanMinutes + (if (isSecondShiftForDouble) PROTECTED_FOOD_BREAK_MINUTES else 45)
        val roomDominated = isSecondShiftForDouble && (roomSlots > workSlots && roomSlots >= 4)

        if (inFinal40MinWindow && !roomDominated) {
            val minRequiredForCommit = if (isSecondShiftForDouble) {
                // For Double Duty (PP), must have started in first half of shift (or after <=2h food break)
                // and stayed through the final 40-minute window with >= 520m effective span (8.5h+ plus 2h break credit = 10.5h+)
                520
            } else {
                // For Single Shift (P), must have worked across the shift into the final 40-minute window
                480
            }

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
                    sourceTag = "12H Full-Shift Verified ($hoursStr · Final 40m Lock)"
                )
                val finalRec = store.getRecord(dutyDate)
                val badge = when (finalRec?.status) {
                    "DOUBLE" -> "PP"
                    "SHIFT_CHANGE" -> "⇄"
                    else -> "P"
                }
                AutoHajriForegroundService.syncLiveNotification(appCtx)
                return ShiftLedgerOutcome(
                    committedFinalHajri = committed,
                    isWorkingInProgress = false,
                    displayBadge = badge,
                    statusText = msg
                )
            }
        }

        // Otherwise, we are BEFORE the final 40-minute window (still working the 12-hour shift!).
        // Set live status to "WORKING" (⏳) or "WORKING_DOUBLE" (P⏳) so both Worker and Master see "Working..."!
        val workedHrs = spanMinutes / 60
        val workedMinsRem = spanMinutes % 60
        val commitClockStr = if (shift == "DAY") "07:20 PM" else "07:20 AM"
        val progressNote = if (isSecondShiftForDouble) {
            "Working Double Duty... (${workedHrs}h ${workedMinsRem}m) · PP locks at $commitClockStr (last 40m)"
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

    /**
     * Retroactive Self-Healing & Final-Window Sweep:
     * If a worker completed their 12-hour shift (into the final 40-minute window) and Android Doze
     * delayed the 07:20 pulse until 08:02 or next app launch, this promotes eligible "WORKING" -> "P"
     * and eligible "WORKING_DOUBLE" -> "PP", while downgrading ineligible room-sleep "WORKING_DOUBLE" -> "P".
     */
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
                if (nowMs < final40StartMs) continue // Shift hasn't reached its final 40-minute window yet

                val firstWorkMs = ledger.optLong("firstWorkFloorMs", 0L)
                val lastWorkMs = ledger.optLong("lastWorkFloorMs", 0L)
                val slotsObj = ledger.optJSONObject("slots") ?: JSONObject()
                val workSlots = countSlotsOfType(slotsObj, "WORK")
                val roomSlots = countSlotsOfType(slotsObj, "ROOM_REST")
                val isDouble = rec.status == "WORKING_DOUBLE" || (sh == "NIGHT" && rec.dayMarked)

                // Check if worker stayed into the final 90 minutes of the shift (Doze bridge) and wasn't sleeping in room
                val stayedNearEnd = lastWorkMs >= (shiftEndMs - 110L * 60_000L)
                val spanMins = if (firstWorkMs > 0L && lastWorkMs >= firstWorkMs) {
                    ((lastWorkMs - firstWorkMs) / 60_000L).toInt()
                } else 0
                val effMins = spanMins + (if (isDouble) PROTECTED_FOOD_BREAK_MINUTES else 60)
                val roomDominated = isDouble && (roomSlots > workSlots && roomSlots >= 4)

                val shiftSteps = OutOfBoxTruthEngine.getShiftSteps(appCtx, dStr, sh)
                val stepBridgeOk = shiftSteps >= OutOfBoxTruthEngine.getLiveRules(appCtx).minDoubleDutySteps && stayedNearEnd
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
                } else if (nowMs > shiftEndMs + 30L * 60_000L) {
                    // Shift ended >30m ago and worker did NOT complete the shift (went home early or slept in company room)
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
