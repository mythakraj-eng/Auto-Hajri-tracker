package com.autohajri.tracker

import android.content.Context
import android.location.Location
import java.util.Locale

object CompanyRoomGuard {

    private const val PREFS_NAME = "auto_hajri_company_room_guard"
    const val MODE_NORMAL_COMMUTER = "NORMAL_COMMUTER"
    const val MODE_RESIDENT_DAY_ONLY = "RESIDENT_DAY_ONLY"
    const val MODE_RESIDENT_NIGHT_ONLY = "RESIDENT_NIGHT_ONLY"
    const val MODE_RESIDENT_SMART_AI = "RESIDENT_SMART_ROOM"

    data class RoomConfig(
        val mode: String,
        val hasRoomPin: Boolean,
        val roomLat: Double,
        val roomLng: Double,
        val roomRadiusMeters: Float
    )

    fun getConfig(context: Context): RoomConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val mode = prefs.getString("resident_mode", MODE_RESIDENT_SMART_AI) ?: MODE_RESIDENT_SMART_AI
        return RoomConfig(
            mode = mode,
            hasRoomPin = prefs.getBoolean("has_room_pin", false),
            roomLat = prefs.getString("room_lat", "0.0")?.toDoubleOrNull() ?: 0.0,
            roomLng = prefs.getString("room_lng", "0.0")?.toDoubleOrNull() ?: 0.0,
            roomRadiusMeters = prefs.getFloat("room_radius_m", 26f)
        )
    }

    fun modeToInt(mode: String): Int = when (mode) {
        MODE_RESIDENT_DAY_ONLY -> 1
        MODE_RESIDENT_NIGHT_ONLY -> 2
        MODE_NORMAL_COMMUTER -> 3
        else -> 0
    }

    fun intToMode(code: Int): String = when (code) {
        1 -> MODE_RESIDENT_DAY_ONLY
        2 -> MODE_RESIDENT_NIGHT_ONLY
        3 -> MODE_NORMAL_COMMUTER
        else -> MODE_RESIDENT_SMART_AI
    }

    fun getModeInt(context: Context): Int = modeToInt(getConfig(context).mode)

    fun setMode(context: Context, code: Int) {
        setResidentMode(context, intToMode(code))
    }

    fun saveRoomPin(context: Context, lat: Double, lng: Double, radiusMeters: Float = 26f) {
        saveRoomExclusionSpot(context, lat, lng, radiusMeters)
    }

    fun setResidentMode(context: Context, mode: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("resident_mode", mode)
            .apply()
    }

    fun saveRoomExclusionSpot(context: Context, lat: Double, lng: Double, radiusMeters: Float = 26f) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean("has_room_pin", true)
            .putString("room_lat", lat.toString())
            .putString("room_lng", lng.toString())
            .putFloat("room_radius_m", radiusMeters)
            .apply()
    }

    fun clearRoomExclusionSpot(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean("has_room_pin", false)
            .apply()
    }

    fun modeDisplayName(context: Context): String {
        val cfg = getConfig(context)
        val pinSuffix = if (cfg.hasRoomPin) " + Room Pin" else ""
        return when (cfg.mode) {
            MODE_RESIDENT_DAY_ONLY -> "🏠 Room Resident: Day Only$pinSuffix"
            MODE_RESIDENT_NIGHT_ONLY -> "🏠 Room Resident: Night Only$pinSuffix"
            MODE_RESIDENT_SMART_AI -> "🧠 Self-Learning Personal Habit AI$pinSuffix"
            else -> "🚶 Standard GPS Commuter"
        }
    }

    fun shouldBlockAsCompanyRoomRest(
        context: Context,
        store: AttendanceStore,
        location: Location,
        activeShift: String
    ): Pair<Boolean, String> {
        val roomCfg = getConfig(context)
        val dutyCfg = store.getConfig()

        if (roomCfg.mode == MODE_RESIDENT_DAY_ONLY && activeShift == "NIGHT") {
            WorkEnvironmentClassifier.observeOutsideOrRestSample(context, store, location)
            return true to "Company Room Resident (Day Shift Only) — Night sleep hours ignored"
        }
        if (roomCfg.mode == MODE_RESIDENT_NIGHT_ONLY && activeShift == "DAY") {
            WorkEnvironmentClassifier.observeOutsideOrRestSample(context, store, location)
            return true to "Company Room Resident (Night Shift Only) — Day sleep hours ignored"
        }

        if (roomCfg.hasRoomPin && dutyCfg.isSet) {
            val distToRoom = store.calculateDistanceMeters(
                location.latitude, location.longitude, roomCfg.roomLat, roomCfg.roomLng
            )
            val distToWork = store.calculateDistanceMeters(
                location.latitude, location.longitude, dutyCfg.lat, dutyCfg.lng
            )
            val effectiveRoomRadius = getEffectiveRoomRadiusMeters(context, roomCfg.roomRadiusMeters)
            if (distToRoom <= effectiveRoomRadius && distToRoom + 5f < distToWork) {
                recordRoomDistanceObservation(context, distToRoom)
                WorkEnvironmentClassifier.observeOutsideOrRestSample(context, store, location)
                return true to String.format(
                    Locale.US,
                    "In Company Room (%dm) — Food/Rest break paused until return to work floor",
                    distToRoom.toInt()
                )
            }
        }

        val isResident = roomCfg.mode == MODE_RESIDENT_SMART_AI ||
            roomCfg.hasRoomPin ||
            WorkEnvironmentClassifier.isAutoDetectedCompanyResident(context)

        if (isResident) {
            val audit = WorkEnvironmentClassifier.analyzeEnvironment(context, store, location)
            if (!audit.isWorkFloorConfirmed) {
                return true to "Personal Room/Rest State Detected: ${audit.summary}"
            }
        }

        if (roomCfg.hasRoomPin) {
            val distToRoom = store.calculateDistanceMeters(
                location.latitude, location.longitude, roomCfg.roomLat, roomCfg.roomLng
            )
            recordFloorDistanceObservation(context, distToRoom)
        }
        WorkEnvironmentClassifier.observeVerifiedWorkSample(context, store, location)
        return false to ""
    }

    fun getEffectiveRoomRadiusMeters(context: Context, fallbackRadius: Float = 26f): Float {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val samples = prefs.getInt("calib_samples", 0)
        if (samples < 10) return fallbackRadius
        val avgRoom = prefs.getFloat("calib_avg_room_m", -1f)
        val avgFloor = prefs.getFloat("calib_avg_floor_m", -1f)
        return computeCalibratedRadiusMeters(avgRoom, avgFloor, fallbackRadius)
    }

    fun computeCalibratedRadiusMeters(avgRoomDist: Float, avgFloorDist: Float, fallback: Float = 26f): Float {
        if (avgRoomDist < 0f || avgFloorDist <= avgRoomDist + 6f) return fallback
        val midpoint = (avgRoomDist + avgFloorDist) * 0.5f
        return midpoint.coerceIn(14f, 40f)
    }

    private fun recordRoomDistanceObservation(context: Context, distMeters: Float) {
        if (!distMeters.isFinite() || distMeters < 0f || distMeters > 80f) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val prev = prefs.getFloat("calib_avg_room_m", distMeters)
        val next = prev * 0.85f + distMeters * 0.15f
        prefs.edit()
            .putFloat("calib_avg_room_m", next)
            .putInt("calib_samples", prefs.getInt("calib_samples", 0) + 1)
            .apply()
    }

    private fun recordFloorDistanceObservation(context: Context, distMeters: Float) {
        if (!distMeters.isFinite() || distMeters < 10f || distMeters > 250f) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val prev = prefs.getFloat("calib_avg_floor_m", distMeters)
        val next = prev * 0.85f + distMeters * 0.15f
        prefs.edit()
            .putFloat("calib_avg_floor_m", next)
            .putInt("calib_samples", prefs.getInt("calib_samples", 0) + 1)
            .apply()
    }

    fun isResidentWorker(context: Context): Boolean {
        val cfg = getConfig(context)
        return cfg.mode != MODE_NORMAL_COMMUTER || cfg.hasRoomPin
    }

    fun isWithinRoomPin(context: Context, lat: Double, lng: Double): Boolean {
        val cfg = getConfig(context)
        if (!cfg.hasRoomPin) return false
        val results = FloatArray(1)
        android.location.Location.distanceBetween(lat, lng, cfg.roomLat, cfg.roomLng, results)
        val radius = getEffectiveRoomRadiusMeters(context, cfg.roomRadiusMeters)
        return results[0] <= radius
    }
}
