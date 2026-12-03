package com.autohajri.tracker

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Option B Multi-Sensor + 3-Second Acoustic Machine-Noise FFT Company Room Guard:
 * Protects workers who live inside company rooms/quarters from false Night/Day or false "PP" Double Hajri.
 */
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
        return RoomConfig(
            mode = prefs.getString("resident_mode", MODE_NORMAL_COMMUTER) ?: MODE_NORMAL_COMMUTER,
            hasRoomPin = prefs.getBoolean("has_room_pin", false),
            roomLat = prefs.getString("room_lat", "0.0")?.toDoubleOrNull() ?: 0.0,
            roomLng = prefs.getString("room_lng", "0.0")?.toDoubleOrNull() ?: 0.0,
            roomRadiusMeters = prefs.getFloat("room_radius_m", 28f)
        )
    }

    fun setResidentMode(context: Context, mode: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("resident_mode", mode)
            .apply()
    }

    fun saveRoomExclusionSpot(context: Context, lat: Double, lng: Double, radiusMeters: Float = 28f) {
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
            MODE_RESIDENT_DAY_ONLY -> "🏠 Room Resident: Day Only + AI Mic$pinSuffix"
            MODE_RESIDENT_NIGHT_ONLY -> "🏠 Room Resident: Night Only + AI Mic$pinSuffix"
            MODE_RESIDENT_SMART_AI -> "🎙 Smart AI Mic FFT + Physics Room Guard$pinSuffix"
            else -> if (cfg.hasRoomPin) "🏠 Room Pin + AI Mic Active" else "🚶 Normal Commuter (Auto Day+Night)"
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

        // 1. Explicit Resident Shift Lock
        if (roomCfg.mode == MODE_RESIDENT_DAY_ONLY && activeShift == "NIGHT") {
            return true to "Company Room Resident (Day Shift Only) — Night sleep hours ignored"
        }
        if (roomCfg.mode == MODE_RESIDENT_NIGHT_ONLY && activeShift == "DAY") {
            return true to "Company Room Resident (Night Shift Only) — Day sleep hours ignored"
        }

        // 2. Room Exclusion GPS Pin check
        if (roomCfg.hasRoomPin && dutyCfg.isSet) {
            val distToRoom = store.calculateDistanceMeters(
                location.latitude, location.longitude, roomCfg.roomLat, roomCfg.roomLng
            )
            val distToWork = store.calculateDistanceMeters(
                location.latitude, location.longitude, dutyCfg.lat, dutyCfg.lng
            )
            if (distToRoom <= roomCfg.roomRadiusMeters && distToRoom + 5f < distToWork) {
                return true to String.format(
                    Locale.US,
                    "Inside Company Room Rest Zone (%dm from room) — attendance paused",
                    distToRoom.toInt()
                )
            }
        }

        // 3. Option B Multi-Sensor Physics + 3-Second Acoustic Machine-Noise FFT Evaluation
        if (roomCfg.mode != MODE_NORMAL_COMMUTER || roomCfg.hasRoomPin) {
            val stepsDelta = recordAndGetDwellStepDelta(context, activeShift)
            val audit = WorkEnvironmentClassifier.analyzeEnvironment(context, stepsDelta)
            if (!audit.isWorkFloorConfirmed) {
                return true to "Quiet Room / Rest Detected: ${audit.summary}"
            }
        }

        return false to ""
    }

    fun recordAndGetDwellStepDelta(context: Context, activeShift: String): Int {
        return try {
            val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return -1
            val stepSensor = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return -1
            val latch = CountDownLatch(1)
            var currentSteps = -1f

            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent?) {
                    if (event != null && event.values.isNotEmpty()) {
                        currentSteps = event.values[0]
                        latch.countDown()
                    }
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }

            sm.registerListener(listener, stepSensor, SensorManager.SENSOR_DELAY_NORMAL)
            latch.await(800, TimeUnit.MILLISECONDS)
            sm.unregisterListener(listener)

            if (currentSteps < 0f) return -1

            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val baseTime = prefs.getLong("step_base_time_$activeShift", 0L)
            val baseSteps = prefs.getFloat("step_base_val_$activeShift", -1f)

            if (baseTime == 0L || baseSteps < 0f || currentSteps < baseSteps || (now - baseTime) > 3 * 3600_000L) {
                prefs.edit()
                    .putLong("step_base_time_$activeShift", now)
                    .putFloat("step_base_val_$activeShift", currentSteps)
                    .apply()
                return -1
            }

            val elapsedMinutes = (now - baseTime) / 60_000L
            val delta = (currentSteps - baseSteps).toInt()
            if (elapsedMinutes >= 12L && delta < 8) {
                0
            } else {
                maxOf(1, delta)
            }
        } catch (_: Exception) {
            -1
        }
    }
}
