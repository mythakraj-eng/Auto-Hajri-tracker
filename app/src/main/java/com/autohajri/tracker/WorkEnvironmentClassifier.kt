package com.autohajri.tracker

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.BatteryManager
import android.os.Looper
import android.os.PowerManager
import org.json.JSONArray
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.exp
import kotlin.math.sqrt

data class EnvironmentAuditResult(
    val score: Int,
    val isWorkFloorConfirmed: Boolean,
    val darkRoomVeto: Boolean,
    val workClusterSimilarity: Double,
    val restClusterSimilarity: Double,
    val relocationSpikeDetected: Boolean,
    val tiltDegrees: Double,
    val vibrationRms: Double,
    val lightLux: Float,
    val isInPocketProximity: Boolean,
    val magneticMicroTesla: Double,
    val magneticJitter: Double,
    val batteryTempC: Double,
    val isCharging: Boolean,
    val isScreenInteractive: Boolean,
    val topDiscriminantSensors: String,
    val summary: String
)

object WorkEnvironmentClassifier {

    private const val PREFS_NAME = "auto_hajri_personal_habit_ai_v91"
    private const val NUM_FEATURES = 10
    const val PASS_THRESHOLD = 52

    @Volatile private var cachedAuditResult: EnvironmentAuditResult? = null
    @Volatile private var cachedAuditTimeMs: Long = 0L

    private val FEATURE_NAMES = arrayOf(
        "Micro-GPS", "Motor-EM(µT)", "EM-Jitter", "Tilt(°)", "Floor-Vib",
        "Light(lx)", "Pocket-Prox", "Screen-Use", "Charger", "Temp(°C)"
    )

    data class RawSensorVector(
        val features: DoubleArray,
        val distFromWorkMeters: Double,
        val magMean: Double,
        val magJitter: Double,
        val tiltDegrees: Double,
        val vibrationRms: Double,
        val lightLux: Float,
        val proximityNear: Boolean,
        val screenInteractive: Boolean,
        val isCharging: Boolean,
        val batteryTempC: Double
    )

    fun captureDayOneWorkAnchor(context: Context, store: AttendanceStore, location: Location? = null) {
        val appCtx = context.applicationContext
        val raw = sampleAllZeroPermSensors(appCtx, store, location)
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val workMean = raw.features
        val defaultVars = doubleArrayOf(400.0, 64.0, 2.5, 400.0, 0.04, 2.0, 0.25, 0.25, 0.25, 9.0)
        prefs.edit()
            .putString("work_mean_json", toJsonArray(workMean))
            .putString("work_var_json", toJsonArray(defaultVars))
            .putInt("work_samples_count", maxOf(1, prefs.getInt("work_samples_count", 0)))
            .putString("last_vector_json", toJsonArray(workMean))
            .putLong("last_relocation_work_ms", System.currentTimeMillis())
            .apply()
    }

    fun observeOutsideOrRestSample(context: Context, store: AttendanceStore, location: Location? = null) {
        val appCtx = context.applicationContext
        val raw = sampleAllZeroPermSensors(appCtx, store, location)
        updateClusterEma(appCtx, isWorkCluster = false, vector = raw.features)
    }

    fun observeVerifiedWorkSample(context: Context, store: AttendanceStore, location: Location? = null) {
        val appCtx = context.applicationContext
        val raw = sampleAllZeroPermSensors(appCtx, store, location)
        updateClusterEma(appCtx, isWorkCluster = true, vector = raw.features)
    }

    fun analyzeEnvironment(
        context: Context,
        store: AttendanceStore? = null,
        location: Location? = null
    ): EnvironmentAuditResult {
        val now = System.currentTimeMillis()
        val cached = cachedAuditResult
        val onMainThread = Looper.myLooper() == Looper.getMainLooper()
        if (cached != null && (now - cachedAuditTimeMs < 12_000L || onMainThread)) {
            return cached
        }
        val appCtx = context.applicationContext
        val attStore = store ?: AttendanceStore(appCtx)
        val raw = sampleAllZeroPermSensors(appCtx, attStore, location)
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        recordZoneResidencyObservation(prefs, raw.distFromWorkMeters <= attStore.getConfig().radiusMeters * 1.5)
        val relocationSpike = detectAndRecordRelocationSpike(prefs, raw)

        val workCount = prefs.getInt("work_samples_count", 0)
        val restCount = prefs.getInt("rest_samples_count", 0)

        val workMean = fromJsonArray(prefs.getString("work_mean_json", null), NUM_FEATURES)
            ?: raw.features.clone()
        val workVar = fromJsonArray(prefs.getString("work_var_json", null), NUM_FEATURES)
            ?: doubleArrayOf(400.0, 64.0, 2.5, 400.0, 0.04, 2.0, 0.25, 0.25, 0.25, 9.0)

        val defaultRestMean = doubleArrayOf(
            maxOf(45.0, raw.distFromWorkMeters + 25.0),
            44.0, 0.15, 6.0, 0.005, 1.1, 0.0, 0.0, 0.5, 27.0
        )
        val restMean = fromJsonArray(prefs.getString("rest_mean_json", null), NUM_FEATURES)
            ?: defaultRestMean
        val restVar = fromJsonArray(prefs.getString("rest_var_json", null), NUM_FEATURES)
            ?: doubleArrayOf(600.0, 49.0, 1.5, 225.0, 0.02, 2.0, 0.25, 0.25, 0.25, 9.0)

        val weights = DoubleArray(NUM_FEATURES)
        var weightSum = 0.0
        for (k in 0 until NUM_FEATURES) {
            val diff = workMean[k] - restMean[k]
            val denom = (workVar[k] + restVar[k]).coerceAtLeast(1e-4)
            val fisher = (diff * diff) / denom
            // V10.3 Real-World Non-Gimmicky Priors:
            // High weight on Micro-GPS (0), Pocket Motion RMS (4), Tilt Posture (3),
            // Covered-Pocket vs Dark-Room Lux/Proximity (5, 6), and Charger State (8).
            // Near-zero weight on gimmicky Battery Temp (9) and static Magnetic uT (1).
            val coldStartPrior = when (k) {
                0 -> 1.8 // Micro-GPS work vs room cluster
                3 -> 1.5 // Tilt angle (pocket posture vs flat bed)
                4 -> 1.9 // Pocket motion RMS vs dead-still bed
                5 -> 1.3 // Ambient Light Lux
                6 -> 1.4 // Pocket Proximity cover
                8 -> 1.6 // Charger plugged-in sleep indicator
                2 -> 0.8 // Dynamic Magnetic jitter only
                1 -> 0.15 // Static Magnetic uT down-weighted (iron bed protection)
                9 -> 0.05 // Battery Temp °C down-weighted (weather/charging protection)
                else -> 0.5
            }
            weights[k] = if (workCount >= 3 && restCount >= 3) {
                (0.3 * coldStartPrior + 0.7 * fisher).coerceIn(0.05, 12.0)
            } else {
                coldStartPrior
            }
            weightSum += weights[k]
        }
        for (k in 0 until NUM_FEATURES) {
            weights[k] = weights[k] / weightSum.coerceAtLeast(1e-6)
        }

        var distToWorkSq = 0.0
        var distToRestSq = 0.0
        for (k in 0 until NUM_FEATURES) {
            val xk = raw.features[k]
            val dw = xk - workMean[k]
            val dr = xk - restMean[k]
            distToWorkSq += weights[k] * ((dw * dw) / workVar[k].coerceAtLeast(1e-4))
            distToRestSq += weights[k] * ((dr * dr) / restVar[k].coerceAtLeast(1e-4))
        }

        val workSim = exp(-0.35 * distToWorkSq).coerceIn(0.01, 0.99)
        val restSim = exp(-0.35 * distToRestSq).coerceIn(0.01, 0.99)

        var contrastiveScore = ((workSim / (workSim + restSim).coerceAtLeast(1e-6)) * 100.0).toInt()

        if (raw.vibrationRms >= 0.09 || (raw.magJitter >= 1.8 && raw.vibrationRms >= 0.05)) {
            contrastiveScore = maxOf(contrastiveScore, 68)
        }

        val sinceWorkRelocationMin = (System.currentTimeMillis() - prefs.getLong("last_relocation_work_ms", 0L)) / 60_000L
        if (relocationSpike && raw.distFromWorkMeters <= 80.0) {
            contrastiveScore = maxOf(contrastiveScore, 74)
        } else if (sinceWorkRelocationMin in 0..180 && raw.distFromWorkMeters <= 60.0) {
            contrastiveScore = maxOf(contrastiveScore, 62)
        }

        val lastScreenOnMs = prefs.getLong("last_screen_interactive_ms", System.currentTimeMillis())
        val screenOffHours = (System.currentTimeMillis() - lastScreenOnMs) / 3600_000.0
        val isDeepBedroomSleep = (raw.lightLux in 0f..3.5f) &&
            (!raw.proximityNear) &&
            (raw.tiltDegrees < 14.0) &&
            (raw.vibrationRms < 0.03) &&
            (raw.magJitter < 0.8) &&
            (!raw.screenInteractive) &&
            (screenOffHours >= 3.5)

        if (isDeepBedroomSleep) {
            contrastiveScore = 15
            updateClusterEma(appCtx, isWorkCluster = false, vector = raw.features)
        }

        val finalScore = contrastiveScore.coerceIn(0, 100)
        val confirmed = finalScore >= PASS_THRESHOLD && !isDeepBedroomSleep

        val topIndices = (0 until NUM_FEATURES).sortedByDescending { weights[it] }.take(3)
        val topSensorsStr = topIndices.joinToString("+") { idx ->
            String.format(Locale.US, "%s(%.0f%%)", FEATURE_NAMES[idx], weights[idx] * 100.0)
        }

        val summary = String.format(
            Locale.US,
            "%s (%d/100) · WorkSim %.0f%% vs RoomSim %.0f%% · Top AI Weights: %s",
            if (confirmed) "WORK CLUSTER" else "ROOM/REST CLUSTER",
            finalScore,
            workSim * 100.0,
            restSim * 100.0,
            topSensorsStr
        )

        val res = EnvironmentAuditResult(
            score = finalScore,
            isWorkFloorConfirmed = confirmed,
            darkRoomVeto = isDeepBedroomSleep,
            workClusterSimilarity = workSim,
            restClusterSimilarity = restSim,
            relocationSpikeDetected = relocationSpike,
            tiltDegrees = raw.tiltDegrees,
            vibrationRms = raw.vibrationRms,
            lightLux = raw.lightLux,
            isInPocketProximity = raw.proximityNear,
            magneticMicroTesla = raw.magMean,
            magneticJitter = raw.magJitter,
            batteryTempC = raw.batteryTempC,
            isCharging = raw.isCharging,
            isScreenInteractive = raw.screenInteractive,
            topDiscriminantSensors = topSensorsStr,
            summary = summary
        )
        cachedAuditResult = res
        cachedAuditTimeMs = System.currentTimeMillis()
        saveLastAudit(appCtx, res)
        return res
    }

    private fun sampleAllZeroPermSensors(
        context: Context,
        store: AttendanceStore,
        location: Location?
    ): RawSensorVector {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        var lightLux = 50f
        var proximityNear = false
        val accelMagnitudes = mutableListOf<Double>()
        var lastAx = 0.0
        var lastAy = 0.0
        var lastAz = 9.8
        val magMagnitudes = mutableListOf<Double>()

        val isMainLooper = Looper.myLooper() == Looper.getMainLooper()
        if (sm != null && !isMainLooper) {
            val lightSensor = sm.getDefaultSensor(Sensor.TYPE_LIGHT)
            val proxSensor = sm.getDefaultSensor(Sensor.TYPE_PROXIMITY)
            val accelSensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            val magSensor = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)

            val latch = CountDownLatch(1)
            val maxProx = proxSensor?.maximumRange ?: 5f

            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent?) {
                    if (event == null) return
                    when (event.sensor.type) {
                        Sensor.TYPE_LIGHT -> if (event.values.isNotEmpty()) lightLux = event.values[0]
                        Sensor.TYPE_PROXIMITY -> if (event.values.isNotEmpty()) {
                            proximityNear = event.values[0] < maxProx && event.values[0] < 3.0f
                        }
                        Sensor.TYPE_ACCELEROMETER -> if (event.values.size >= 3) {
                            val x = event.values[0].toDouble()
                            val y = event.values[1].toDouble()
                            val z = event.values[2].toDouble()
                            lastAx = x; lastAy = y; lastAz = z
                            accelMagnitudes.add(sqrt(x * x + y * y + z * z))
                            if (accelMagnitudes.size >= 18) latch.countDown()
                        }
                        Sensor.TYPE_MAGNETIC_FIELD -> if (event.values.size >= 3) {
                            val bx = event.values[0].toDouble()
                            val by = event.values[1].toDouble()
                            val bz = event.values[2].toDouble()
                            magMagnitudes.add(sqrt(bx * bx + by * by + bz * bz))
                        }
                    }
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }

            lightSensor?.let { sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_FASTEST) }
            proxSensor?.let { sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_FASTEST) }
            accelSensor?.let { sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME) }
            magSensor?.let { sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME) }

            runCatching { latch.await(320, TimeUnit.MILLISECONDS) }
            sm.unregisterListener(listener)
        }

        val gNorm = sqrt(lastAx * lastAx + lastAy * lastAy + lastAz * lastAz).coerceAtLeast(0.001)
        val tiltDegrees = acos((abs(lastAz) / gNorm).coerceIn(0.0, 1.0)) * (180.0 / PI)

        val vibrationRms = if (accelMagnitudes.size >= 3) {
            val mean = accelMagnitudes.average()
            sqrt(accelMagnitudes.map { (it - mean) * (it - mean) }.average())
        } else 0.0

        val magMean = if (magMagnitudes.isNotEmpty()) magMagnitudes.average() else 45.0
        val magJitter = if (magMagnitudes.size >= 2) {
            sqrt(magMagnitudes.map { (it - magMean) * (it - magMean) }.average())
        } else 0.0

        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val screenInteractive = runCatching { pm?.isInteractive == true }.getOrDefault(true)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (screenInteractive) {
            prefs.edit().putLong("last_screen_interactive_ms", System.currentTimeMillis()).apply()
        }

        val battIntent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val plugged = battIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val isCharging = plugged != 0
        val tempTenths = battIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 300) ?: 300
        val batteryTempC = tempTenths / 10.0

        val cfg = store.getConfig()
        val distFromWork = if (location != null && cfg.isSet) {
            store.calculateDistanceMeters(location.latitude, location.longitude, cfg.lat, cfg.lng).toDouble()
        } else {
            val (lastDist, _, _) = store.getLastRadarSummary()
            if (lastDist >= 0f) lastDist.toDouble() else 0.0
        }

        val logLux = kotlin.math.ln(1.0 + lightLux.coerceAtLeast(0f).toDouble())
        val features = doubleArrayOf(
            distFromWork,
            magMean,
            magJitter,
            tiltDegrees,
            vibrationRms,
            logLux,
            if (proximityNear) 1.0 else 0.0,
            if (screenInteractive) 1.0 else 0.0,
            if (isCharging) 1.0 else 0.0,
            batteryTempC
        )

        return RawSensorVector(
            features = features,
            distFromWorkMeters = distFromWork,
            magMean = magMean,
            magJitter = magJitter,
            tiltDegrees = tiltDegrees,
            vibrationRms = vibrationRms,
            lightLux = lightLux,
            proximityNear = proximityNear,
            screenInteractive = screenInteractive,
            isCharging = isCharging,
            batteryTempC = batteryTempC
        )
    }

    private fun detectAndRecordRelocationSpike(
        prefs: android.content.SharedPreferences,
        raw: RawSensorVector
    ): Boolean {
        val prevVec = fromJsonArray(prefs.getString("last_vector_json", null), NUM_FEATURES)
        prefs.edit().putString("last_vector_json", toJsonArray(raw.features)).apply()
        if (prevVec == null) return false

        val gpsJump = abs(raw.features[0] - prevVec[0]) >= 12.0
        val magJump = abs(raw.features[1] - prevVec[1]) >= 5.0
        val tiltOrMotion = raw.vibrationRms >= 0.15 || abs(raw.features[3] - prevVec[3]) >= 20.0

        val spike = (gpsJump && magJump) || (gpsJump && tiltOrMotion) || (magJump && raw.vibrationRms >= 0.22)
        if (spike && raw.distFromWorkMeters <= 90.0) {
            prefs.edit().putLong("last_relocation_work_ms", System.currentTimeMillis()).apply()
        }
        return spike
    }

    private fun recordZoneResidencyObservation(
        prefs: android.content.SharedPreferences,
        insideCompound: Boolean
    ) {
        val oldRate = prefs.getFloat("compound_residency_ema", 0.5f)
        val sample = if (insideCompound) 1.0f else 0.0f
        val newRate = (0.92f * oldRate + 0.08f * sample).coerceIn(0f, 1f)
        prefs.edit().putFloat("compound_residency_ema", newRate).apply()
    }

    fun isAutoDetectedCompanyResident(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getFloat("compound_residency_ema", 0.5f) >= 0.78f
    }

    private fun updateClusterEma(context: Context, isWorkCluster: Boolean, vector: DoubleArray) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val meanKey = if (isWorkCluster) "work_mean_json" else "rest_mean_json"
        val varKey = if (isWorkCluster) "work_var_json" else "rest_var_json"
        val countKey = if (isWorkCluster) "work_samples_count" else "rest_samples_count"

        val count = prefs.getInt(countKey, 0)
        val curMean = fromJsonArray(prefs.getString(meanKey, null), NUM_FEATURES)
        val curVar = fromJsonArray(prefs.getString(varKey, null), NUM_FEATURES)

        if (curMean == null || curVar == null || count == 0) {
            val initVar = doubleArrayOf(400.0, 64.0, 2.5, 400.0, 0.04, 2.0, 0.25, 0.25, 0.25, 9.0)
            prefs.edit()
                .putString(meanKey, toJsonArray(vector))
                .putString(varKey, toJsonArray(initVar))
                .putInt(countKey, 1)
                .apply()
            return
        }

        val alpha = if (count < 10) 0.22 else 0.10
        val newMean = DoubleArray(NUM_FEATURES)
        val newVar = DoubleArray(NUM_FEATURES)
        for (k in 0 until NUM_FEATURES) {
            val delta = vector[k] - curMean[k]
            newMean[k] = curMean[k] + alpha * delta
            newVar[k] = ((1.0 - alpha) * (curVar[k] + alpha * delta * delta)).coerceAtLeast(1e-4)
        }

        prefs.edit()
            .putString(meanKey, toJsonArray(newMean))
            .putString(varKey, toJsonArray(newVar))
            .putInt(countKey, count + 1)
            .apply()
    }

    private fun toJsonArray(arr: DoubleArray): String {
        val ja = JSONArray()
        for (v in arr) ja.put(if (v.isFinite()) v else 0.0)
        return ja.toString()
    }

    private fun fromJsonArray(raw: String?, expectedSize: Int): DoubleArray? {
        if (raw.isNullOrBlank()) return null
        return try {
            val ja = JSONArray(raw)
            if (ja.length() < expectedSize) return null
            DoubleArray(expectedSize) { i -> ja.optDouble(i, 0.0) }
        } catch (_: Exception) {
            null
        }
    }

    private fun saveLastAudit(context: Context, res: EnvironmentAuditResult) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt("last_score", res.score)
            .putBoolean("last_confirmed", res.isWorkFloorConfirmed)
            .putString("last_summary", res.summary)
            .putLong("last_time_ms", System.currentTimeMillis())
            .apply()
    }

    fun getLastAuditSummary(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString("last_summary", "Self-Learning 10-Sensor Engine Ready")
            ?: "Self-Learning 10-Sensor Engine Ready"
    }
}
