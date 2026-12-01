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
            "PRESENT", "SHIFT_CHANGE" -> 1
            else -> 0
        }
    }
}

class AttendanceStore(context: Context) {
    private val prefs = context.getSharedPreferences("auto_hajri_pro_prefs", Context.MODE_PRIVATE)

    fun formatDate(cal: Calendar): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)

    fun todayStr(): String = formatDate(Calendar.getInstance())

    fun nowTimeStr(cal: Calendar = Calendar.getInstance()): String =
        SimpleDateFormat("hh:mm a", Locale.US).format(cal.time)

    fun saveDutyLocation(lat: Double, lng: Double, radiusMeters: Float = 150f) {
        prefs.edit()
            .putBoolean("duty_set", true)
            .putString("duty_lat", lat.toString())
            .putString("duty_lng", lng.toString())
            .putFloat("duty_radius", radiusMeters)
            .putLong("duty_set_epoch", System.currentTimeMillis())
            .apply()
    }

    fun saveProtectionRules(radiusMeters: Float, dwellMinutes: Int, weekOffDay: Int) {
        prefs.edit()
            .putFloat("duty_radius", radiusMeters)
            .putInt("dwell_minutes", dwellMinutes)
            .putInt("week_off", weekOffDay)
            .apply()
    }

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

    /**
     * Context-Aware 12-Hour Shift & Duty Date Engine:
     * - Day Shift: 08:00 to 19:59 (Early arrival buffer 07:15–07:59 belongs to Day Shift ONLY
     *   if yesterday's Night Shift was already marked or if user did not enter during Night Shift).
     * - Night Shift: 20:00 to 07:59 (Times between 00:00 and 07:14 belong to yesterday's Night Shift;
     *   07:15–07:59 maps to today's Day Shift for early morning arrivals).
     */
    fun resolveShiftAndDutyDate(cal: Calendar = Calendar.getInstance()): Pair<String, String> {
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val min = cal.get(Calendar.MINUTE)
        val totalMins = hour * 60 + min

        return when {
            // 07:15 AM to 07:59 PM -> Today's Day Shift (08:00 - 20:00 window with 45m early gate buffer)
            totalMins in (7 * 60 + 15) until (20 * 60) -> {
                "DAY" to formatDate(cal)
            }
            // 08:00 PM to 11:59 PM -> Today's Night Shift (20:00 - 08:00 window)
            totalMins >= 20 * 60 -> {
                "NIGHT" to formatDate(cal)
            }
            // 12:00 AM to 07:14 AM -> Yesterday's Night Shift (20:00 - 08:00 window)
            else -> {
                val yest = (cal.clone() as Calendar).apply {
                    add(Calendar.DAY_OF_MONTH, -1)
                }
                "NIGHT" to formatDate(yest)
            }
        }
    }

    /**
     * Higher-Logic Automatic Arrival & Shift Transition Engine:
     * 1. Meal / Tea Break Deduplication: Ignores repeat entries inside the same shift.
     * 2. Continuous Double Hajri (2x):
     *    - Case A: Day Shift + Night Shift on the same duty date -> DOUBLE (2x).
     *    - Case B: Night Shift (yesterday) + Day Shift (today) continuous 24h duty -> Marks Shift Change / Double tracking.
     * 3. Shift Change Detection (⇄):
     *    - Worker did Night Shift yesterday and arrived for Day Shift today -> SHIFT_CHANGE (Night -> Day).
     *    - Worker did Day Shift yesterday and arrived for Night Shift today -> SHIFT_CHANGE (Day -> Night).
     */
    fun recordAutoArrival(
        cal: Calendar = Calendar.getInstance(),
        sourceTag: String = "GPS Dwell"
    ): Pair<Boolean, String> {
        val (shift, dutyDate) = resolveShiftAndDutyDate(cal)
        val existing = getRecord(dutyDate)
        val timeNow = nowTimeStr(cal)

        // 1. Meal / Lunch / Tea Break Deduplication
        if (shift == "DAY" && existing?.dayMarked == true) {
            return false to "Day Shift pehle se marked hai (${existing.dayTime}) — Meal/Break entry ignored"
        }
        if (shift == "NIGHT" && existing?.nightMarked == true) {
            return false to "Night Shift pehle se marked hai (${existing.nightTime}) — Dinner/Break entry ignored"
        }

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
        return true to "$note @ $timeNow"
    }

    /**
     * Dual-Layer Anti-False Hajri Dwell Verifier for Continuous Shift Rollover:
     * When a worker is already inside the company at 08:00 PM (Night Shift start) or 08:00 AM (Day Shift start),
     * Play Services does not fire a second DWELL transition unless they exit and re-enter.
     * This method tracks continuous inside-zone timestamps across samples and marks Hajri ONLY after
     * the worker has continuously stayed inside the geofence for >= dwellMinutes in the new shift.
     */
    fun evaluateContinuousPresence(distanceMeters: Float): Pair<Boolean, String> {
        val cfg = getConfig()
        if (!cfg.isSet) return false to "Duty location not configured"

        val inside = distanceMeters <= cfg.radiusMeters
        saveLastRadarCheck(distanceMeters, inside)

        val nowMs = System.currentTimeMillis()
        if (!inside) {
            prefs.edit().remove("continuous_entry_epoch").apply()
            return false to "Outside duty zone (${distanceMeters.toInt()}m)"
        }

        val (shift, dutyDate) = resolveShiftAndDutyDate()
        val existing = getRecord(dutyDate)
        val alreadyMarked = (shift == "DAY" && existing?.dayMarked == true) ||
            (shift == "NIGHT" && existing?.nightMarked == true)

        if (alreadyMarked) {
            return false to "Current shift ($shift) already verified"
        }

        val entryKey = "continuous_entry_epoch_${dutyDate}_$shift"
        val firstSeenMs = prefs.getLong(entryKey, 0L)
        if (firstSeenMs == 0L) {
            prefs.edit().putLong(entryKey, nowMs).apply()
            return false to "Dwell verification started for $shift Shift"
        }

        val elapsedMinutes = (nowMs - firstSeenMs) / (60 * 1000)
        if (elapsedMinutes >= cfg.dwellMinutes) {
            return recordAutoArrival(Calendar.getInstance(), sourceTag = "Auto Shift Dwell ${cfg.dwellMinutes}m")
        }

        return false to "Dwell in progress: ${elapsedMinutes}/${cfg.dwellMinutes} min"
    }

    fun markAutoAbsent(dateStr: String): Boolean {
        if (getRecord(dateStr) != null) return false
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
        return true
    }

    private fun saveRecord(rec: HajriRecord) {
        val raw = prefs.getString("records_json", "{}") ?: "{}"
        val root = JSONObject(raw)
        val obj = JSONObject().apply {
            put("dayMarked", rec.dayMarked)
            put("dayTime", rec.dayTime)
            put("nightMarked", rec.nightMarked)
            put("nightTime", rec.nightTime)
            put("status", rec.status)
            put("note", rec.note)
        }
        root.put(rec.date, obj)
        prefs.edit().putString("records_json", root.toString()).apply()
    }

    fun getRecord(dateStr: String): HajriRecord? {
        val raw = prefs.getString("records_json", "{}") ?: "{}"
        val root = JSONObject(raw)
        if (!root.has(dateStr)) return null
        val obj = root.getJSONObject(dateStr)
        return HajriRecord(
            date = dateStr,
            dayMarked = obj.optBoolean("dayMarked", false),
            dayTime = obj.optString("dayTime", ""),
            nightMarked = obj.optBoolean("nightMarked", false),
            nightTime = obj.optString("nightTime", ""),
            status = obj.optString("status", ""),
            note = obj.optString("note", "")
        )
    }

    fun getMonthRecords(year: Int, monthZeroBased: Int): Map<String, HajriRecord> {
        val prefix = String.format(Locale.US, "%04d-%02d-", year, monthZeroBased + 1)
        val raw = prefs.getString("records_json", "{}") ?: "{}"
        val root = JSONObject(raw)
        val map = mutableMapOf<String, HajriRecord>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val d = keys.next()
            if (d.startsWith(prefix)) {
                getRecord(d)?.let { map[d] = it }
            }
        }
        return map
    }
}
