package com.autohajri.tracker

import android.content.Context
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class DutyConfig(
    val lat: Double,
    val lng: Double,
    val radiusMeters: Float,
    val cutoffHour: Int,
    val cutoffMinute: Int,
    val weekOffDay: Int, // Calendar.SUNDAY = 1
    val isSet: Boolean
)

data class HajriRecord(
    val date: String,
    val status: String, // PRESENT or ABSENT
    val time: String,
    val mode: String    // Auto GPS, Auto Cutoff, Manual
)

class AttendanceStore(context: Context) {
    private val prefs = context.getSharedPreferences("auto_hajri_prefs", Context.MODE_PRIVATE)

    fun todayStr(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    fun nowTimeStr(): String = SimpleDateFormat("hh:mm a", Locale.US).format(Date())

    fun saveDutyLocation(lat: Double, lng: Double, radiusMeters: Float = 150f) {
        prefs.edit()
            .putBoolean("duty_set", true)
            .putString("duty_lat", lat.toString())
            .putString("duty_lng", lng.toString())
            .putFloat("duty_radius", radiusMeters)
            .apply()
    }

    fun saveCutoff(hour: Int, minute: Int, weekOffDay: Int) {
        prefs.edit()
            .putInt("cutoff_hour", hour)
            .putInt("cutoff_min", minute)
            .putInt("week_off", weekOffDay)
            .apply()
    }

    fun getConfig(): DutyConfig {
        val isSet = prefs.getBoolean("duty_set", false)
        val lat = prefs.getString("duty_lat", "0.0")?.toDoubleOrNull() ?: 0.0
        val lng = prefs.getString("duty_lng", "0.0")?.toDoubleOrNull() ?: 0.0
        val radius = prefs.getFloat("duty_radius", 150f)
        val hour = prefs.getInt("cutoff_hour", 11)
        val minute = prefs.getInt("cutoff_min", 0)
        val weekOff = prefs.getInt("week_off", Calendar.SUNDAY)
        return DutyConfig(lat, lng, radius, hour, minute, weekOff, isSet)
    }

    fun markAttendance(dateStr: String, status: String, mode: String, overwrite: Boolean = true): Boolean {
        val raw = prefs.getString("records_json", "{}") ?: "{}"
        val root = JSONObject(raw)
        if (!overwrite && root.has(dateStr)) return false

        val obj = JSONObject().apply {
            put("status", status)
            put("time", nowTimeStr())
            put("mode", mode)
        }
        root.put(dateStr, obj)
        prefs.edit().putString("records_json", root.toString()).apply()
        return true
    }

    fun getRecord(dateStr: String): HajriRecord? {
        val raw = prefs.getString("records_json", "{}") ?: "{}"
        val root = JSONObject(raw)
        if (!root.has(dateStr)) return null
        val obj = root.getJSONObject(dateStr)
        return HajriRecord(
            date = dateStr,
            status = obj.optString("status", ""),
            time = obj.optString("time", ""),
            mode = obj.optString("mode", "")
        )
    }

    fun getAllRecords(): List<HajriRecord> {
        val raw = prefs.getString("records_json", "{}") ?: "{}"
        val root = JSONObject(raw)
        val list = mutableListOf<HajriRecord>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val d = keys.next()
            val obj = root.getJSONObject(d)
            list.add(
                HajriRecord(
                    date = d,
                    status = obj.optString("status", ""),
                    time = obj.optString("time", ""),
                    mode = obj.optString("mode", "")
                )
            )
        }
        return list.sortedByDescending { it.date }
    }
}
