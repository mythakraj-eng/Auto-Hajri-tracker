package com.autohajri.tracker

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.wifi.WifiManager
import android.os.Looper
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class OutOfBoxAudit(
    val shiftStepDelta: Int,
    val hardwareStepsAvailable: Boolean,
    val workRadioSimilarity: Double,
    val roomRadioSimilarity: Double,
    val swarmRadioSimilarity: Double,
    val isRadioWallShadowInRoom: Boolean,
    val isSwarmFloorConfirmed: Boolean,
    val isSiliconStepActiveWork: Boolean,
    val isSiliconStepSleepingRoom: Boolean,
    val summary: String
)

data class LiveEngineRules(
    val finalCommitRemainingMins: Int,
    val protectedFoodBreakMins: Int,
    val handoverBlackoutMins: Int,
    val defaultRadiusMeters: Float,
    val minDoubleDutySteps: Int
)

object OutOfBoxTruthEngine {

    private const val PREFS_NAME = "auto_hajri_out_of_box_v103"
    @Volatile private var cachedOobAudit: OutOfBoxAudit? = null
    @Volatile private var cachedOobTimeMs: Long = 0L

    /**
     * Reads Firebase hot-swapped live engine rules (updated from Master App without needing APK reinstall).
     */
    fun getLiveRules(context: Context): LiveEngineRules {
        val p = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return LiveEngineRules(
            finalCommitRemainingMins = p.getInt("rule_final_commit_rem_mins", 40).coerceIn(15, 90),
            protectedFoodBreakMins = p.getInt("rule_food_break_mins", 120).coerceIn(30, 240),
            handoverBlackoutMins = p.getInt("rule_handover_blackout_mins", 42).coerceIn(15, 90),
            defaultRadiusMeters = p.getFloat("rule_default_radius_m", 150f).coerceIn(60f, 500f),
            minDoubleDutySteps = p.getInt("rule_min_double_steps", 180).coerceIn(50, 1000)
        )
    }

    fun applyRemoteLiveRulesJson(context: Context, rulesObj: JSONObject) {
        val p = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        p.edit()
            .putInt("rule_final_commit_rem_mins", rulesObj.optInt("finalCommitRemainingMins", 40))
            .putInt("rule_food_break_mins", rulesObj.optInt("protectedFoodBreakMins", 120))
            .putInt("rule_handover_blackout_mins", rulesObj.optInt("handoverBlackoutMins", 42))
            .putFloat("rule_default_radius_m", rulesObj.optDouble("defaultRadiusMeters", 150.0).toFloat())
            .putInt("rule_min_double_steps", rulesObj.optInt("minDoubleDutySteps", 180))
            .apply()
    }

    /**
     * Samples Silicon Step Counter (TYPE_STEP_COUNTER) + Accelerometer Step Cadence
     * + Ambient Wi-Fi BSSID/dBm Radio Wall-Shadow Vector, and compares against
     * Work Floor vs Company Room vs Co-Worker Swarm.
     */
    fun sampleAndEvaluate(
        context: Context,
        dutyDate: String,
        shift: String,
        envAudit: EnvironmentAuditResult
    ): OutOfBoxAudit {
        val nowMs = System.currentTimeMillis()
        val cached = cachedOobAudit
        val onMain = Looper.myLooper() == Looper.getMainLooper()
        if (cached != null && (nowMs - cachedOobTimeMs < 12_000L || onMain)) {
            return cached
        }
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rules = getLiveRules(appCtx)

        // 1. Sample Silicon Hardware Step Counter + Motion Step-Equivalent
        val (hwStepsNow, hwAvailable) = readSiliconStepCounter(appCtx)
        val shiftStepKey = "shift_steps_${dutyDate}_$shift"
        val stepObj = loadOrInitShiftStepTracker(prefs, shiftStepKey, hwStepsNow, envAudit.tiltDegrees)

        val baseHwSteps = stepObj.optInt("baseHwSteps", hwStepsNow)
        val prevHwSteps = stepObj.optInt("lastHwSteps", hwStepsNow)
        val prevTilt = stepObj.optDouble("lastTiltDeg", envAudit.tiltDegrees)
        var motionEquivSteps = stepObj.optInt("motionEquivSteps", 0)

        // If phone was tilted/moved significantly or has pocket motion, increment motion step equivalent
        val tiltDelta = abs(envAudit.tiltDegrees - prevTilt)
        if (envAudit.vibrationRms >= 0.08 || tiltDelta >= 12.0) {
            val added = ((envAudit.vibrationRms * 120.0).roundToInt() + (if (tiltDelta >= 15.0) 18 else 6)).coerceIn(8, 65)
            motionEquivSteps += added
        }

        val hwDelta = if (hwAvailable && hwStepsNow >= baseHwSteps) {
            hwStepsNow - baseHwSteps
        } else if (hwAvailable && hwStepsNow >= prevHwSteps) {
            stepObj.optInt("accumHwDelta", 0) + (hwStepsNow - prevHwSteps)
        } else 0

        val totalShiftStepUnits = max(hwDelta, motionEquivSteps)

        stepObj.put("lastHwSteps", hwStepsNow)
        stepObj.put("accumHwDelta", hwDelta)
        stepObj.put("motionEquivSteps", motionEquivSteps)
        stepObj.put("totalShiftStepUnits", totalShiftStepUnits)
        stepObj.put("lastTiltDeg", envAudit.tiltDegrees)
        stepObj.put("updatedAtMs", System.currentTimeMillis())
        prefs.edit().putString(shiftStepKey, stepObj.toString()).apply()

        // 2. Sample Ambient Wi-Fi BSSID + dBm RSSI Radio Vector (Zero Wi-Fi Connection Needed!)
        val currentRadioVec = scanAmbientRadioVector(appCtx)
        val workRadioVec = jsonToRadioMap(prefs.getString("work_radio_vec_json", null))
        val roomRadioVec = jsonToRadioMap(prefs.getString("room_radio_vec_json", null))
        val swarmRadioVec = jsonToRadioMap(prefs.getString("swarm_radio_vec_json", null))

        val workRadioSim = cosineSimilarity(currentRadioVec, workRadioVec)
        val roomRadioSim = cosineSimilarity(currentRadioVec, roomRadioVec)
        val swarmRadioSim = cosineSimilarity(currentRadioVec, swarmRadioVec)

        // Auto-Learn Work Radio Vector vs Company Room Radio Shadow Vector
        val isConfirmedSleep = envAudit.darkRoomVeto ||
            (envAudit.isCharging && envAudit.lightLux <= 3.5f && envAudit.vibrationRms < 0.03 && tiltDelta < 4.0)
        if (currentRadioVec.isNotEmpty()) {
            if (isConfirmedSleep) {
                val mergedRoom = blendRadioVectors(roomRadioVec, currentRadioVec, alpha = 0.25)
                prefs.edit().putString("room_radio_vec_json", radioMapToJson(mergedRoom).toString()).apply()
            } else if (envAudit.isWorkFloorConfirmed && totalShiftStepUnits >= 40) {
                val mergedWork = blendRadioVectors(workRadioVec, currentRadioVec, alpha = 0.20)
                prefs.edit().putString("work_radio_vec_json", radioMapToJson(mergedWork).toString()).apply()
            }
            prefs.edit().putString("last_radio_vec_json", radioMapToJson(currentRadioVec).toString()).apply()
        }

        // Evaluate Out-of-the-Box Truth Signals
        val radioWallShadowInRoom = roomRadioVec.isNotEmpty() &&
            roomRadioSim >= 0.68 &&
            (roomRadioSim > workRadioSim + 0.15)

        val swarmFloorConfirmed = (swarmRadioVec.isNotEmpty() && swarmRadioSim >= 0.62) ||
            (workRadioVec.isNotEmpty() && workRadioSim >= 0.65 && !radioWallShadowInRoom)

        val siliconStepActiveWork = totalShiftStepUnits >= rules.minDoubleDutySteps
        val siliconStepSleepingRoom = totalShiftStepUnits < 65 && isConfirmedSleep

        val summary = String.format(
            Locale.US,
            "Silicon Steps: %d (%s) · Radio Match: Work %.0f%% | Swarm %.0f%% | RoomShadow %.0f%%",
            totalShiftStepUnits,
            if (siliconStepActiveWork) "ACTIVE DUTY" else if (siliconStepSleepingRoom) "SLEEPING" else "WARMING UP",
            workRadioSim * 100.0,
            swarmRadioSim * 100.0,
            roomRadioSim * 100.0
        )

        prefs.edit()
            .putString("last_oob_summary", summary)
            .putInt("last_shift_steps", totalShiftStepUnits)
            .apply()

        val resultAudit = OutOfBoxAudit(
            shiftStepDelta = totalShiftStepUnits,
            hardwareStepsAvailable = hwAvailable,
            workRadioSimilarity = workRadioSim,
            roomRadioSimilarity = roomRadioSim,
            swarmRadioSimilarity = swarmRadioSim,
            isRadioWallShadowInRoom = radioWallShadowInRoom,
            isSwarmFloorConfirmed = swarmFloorConfirmed,
            isSiliconStepActiveWork = siliconStepActiveWork,
            isSiliconStepSleepingRoom = siliconStepSleepingRoom,
            summary = summary
        )
        cachedOobAudit = resultAudit
        cachedOobTimeMs = System.currentTimeMillis()
        return resultAudit
    }

    fun getShiftSteps(context: Context, dutyDate: String, shift: String): Int {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString("shift_steps_${dutyDate}_$shift", null) ?: return 0
        return runCatching { JSONObject(raw).optInt("totalShiftStepUnits", 0) }.getOrDefault(0)
    }

    fun getLastRadioVectorJson(context: Context): JSONObject {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString("last_radio_vec_json", null)
        return if (!raw.isNullOrBlank()) {
            runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
        } else JSONObject()
    }

    fun updateSwarmFloorRadioFromFirebase(context: Context, swarmRadioJson: JSONObject?) {
        if (swarmRadioJson == null || swarmRadioJson.length() == 0) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString("swarm_radio_vec_json", swarmRadioJson.toString()).apply()
    }

    fun getLastSummary(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString("last_oob_summary", "Silicon Step-Hub + Radio Wall-Shadow Ready")
            ?: "Silicon Step-Hub + Radio Wall-Shadow Ready"
    }

    private fun readSiliconStepCounter(context: Context): Pair<Int, Boolean> {
        if (Looper.myLooper() == Looper.getMainLooper()) return 0 to false
        return try {
            val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return 0 to false
            val stepSensor = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return 0 to false
            var steps = -1
            val latch = CountDownLatch(1)
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent?) {
                    if (event != null && event.values.isNotEmpty()) {
                        steps = event.values[0].toInt()
                        latch.countDown()
                    }
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }
            sm.registerListener(listener, stepSensor, SensorManager.SENSOR_DELAY_FASTEST)
            runCatching { latch.await(180, TimeUnit.MILLISECONDS) }
            sm.unregisterListener(listener)
            if (steps >= 0) steps to true else 0 to false
        } catch (_: Exception) {
            0 to false
        }
    }

    @Suppress("DEPRECATION")
    private fun scanAmbientRadioVector(context: Context): Map<String, Double> {
        val result = linkedMapOf<String, Double>()
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return result
            val scans = runCatching { wm.scanResults }.getOrNull().orEmpty()
            val topScans = scans
                .filter { !it.BSSID.isNullOrBlank() && it.level in -95..-20 }
                .sortedByDescending { it.level }
                .take(12)
            for (sr in topScans) {
                val bssidKey = sr.BSSID.lowercase(Locale.US).takeLast(8)
                // Convert dBm (-95..-25) into positive linear signal weight (5..80)
                val weight = (100.0 + sr.level.toDouble()).coerceIn(5.0, 80.0)
                result[bssidKey] = weight
            }
            val connInfo = runCatching { wm.connectionInfo }.getOrNull()
            val connBssid = connInfo?.bssid
            if (!connBssid.isNullOrBlank() && connBssid != "02:00:00:00:00:00") {
                val key = connBssid.lowercase(Locale.US).takeLast(8)
                val rssi = connInfo?.rssi?.takeIf { it in -95..-20 } ?: -55
                result[key] = (105.0 + rssi.toDouble()).coerceIn(15.0, 90.0)
            }
        } catch (_: Exception) {
        }
        return result
    }

    private fun cosineSimilarity(a: Map<String, Double>, b: Map<String, Double>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for ((k, va) in a) {
            normA += va * va
            val vb = b[k] ?: 0.0
            dot += va * vb
        }
        for ((_, vb) in b) {
            normB += vb * vb
        }
        val denom = sqrt(normA) * sqrt(normB)
        return if (denom > 1e-6) (dot / denom).coerceIn(0.0, 1.0) else 0.0
    }

    private fun blendRadioVectors(
        existing: Map<String, Double>,
        fresh: Map<String, Double>,
        alpha: Double
    ): Map<String, Double> {
        if (existing.isEmpty()) return fresh
        val allKeys = (existing.keys + fresh.keys).distinct()
        val merged = linkedMapOf<String, Double>()
        for (k in allKeys) {
            val oldV = existing[k] ?: 0.0
            val newV = fresh[k] ?: 0.0
            val v = (1.0 - alpha) * oldV + alpha * newV
            if (v >= 4.0) merged[k] = (v * 10.0).roundToInt() / 10.0
        }
        return merged.entries.sortedByDescending { it.value }.take(14).associate { it.key to it.value }
    }

    private fun radioMapToJson(map: Map<String, Double>): JSONObject {
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k, v)
        return obj
    }

    private fun jsonToRadioMap(raw: String?): Map<String, Double> {
        if (raw.isNullOrBlank()) return emptyMap()
        val map = linkedMapOf<String, Double>()
        runCatching {
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = obj.optDouble(k, 0.0)
            }
        }
        return map
    }

    private fun loadOrInitShiftStepTracker(
        prefs: android.content.SharedPreferences,
        key: String,
        hwStepsNow: Int,
        tiltDegNow: Double
    ): JSONObject {
        val raw = prefs.getString(key, null)
        if (!raw.isNullOrBlank()) {
            runCatching { return JSONObject(raw) }
        }
        return JSONObject().apply {
            put("baseHwSteps", hwStepsNow)
            put("lastHwSteps", hwStepsNow)
            put("accumHwDelta", 0)
            put("motionEquivSteps", 0)
            put("totalShiftStepUnits", 0)
            put("lastTiltDeg", tiltDegNow)
            put("createdAtMs", System.currentTimeMillis())
        }
    }
}
