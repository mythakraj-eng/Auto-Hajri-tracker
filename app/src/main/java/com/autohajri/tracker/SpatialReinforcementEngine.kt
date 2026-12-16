package com.autohajri.tracker

import android.content.Context
import android.location.Location
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class SpatialVoxel(
    val gridI: Int, // 5m North offset index from seed
    val gridJ: Int, // 5m East offset index from seed
    var qWork: Double,
    var qSleep: Double,
    var visits: Int,
    var lastUpdatedMs: Long
) {
    fun zoneType(): String = when {
        qSleep >= 0.55 && qSleep > qWork -> "COMPANY_ROOM"
        qWork >= 0.42 -> "CORE_WORK_FLOOR"
        qWork >= 0.05 -> "GATE_BUFFER"
        else -> "OUTSIDE_NOISE"
    }
}

data class SpatialTopologySummary(
    val seedLat: Double,
    val seedLng: Double,
    val convergedLat: Double,
    val convergedLng: Double,
    val driftCorrectedMeters: Float,
    val confidencePct: Int,
    val totalReinforcedSamples: Int,
    val coreWorkVoxelCount: Int,
    val gateBufferVoxelCount: Int,
    val roomVoxelCount: Int,
    val shedMajorAxisMeters: Float,
    val shedMinorAxisMeters: Float,
    val shedOrientationDeg: Float,
    val swarmContributors: Int,
    val statusHeadline: String,
    val voxels: List<SpatialVoxel>
)

data class SpatialDecision(
    val insideWorkTopology: Boolean,
    val vetoedByRoomOrNoise: Boolean,
    val effectiveDistanceToConvergedM: Float,
    val dynamicCaptureRadiusM: Float,
    val cellZoneType: String,
    val cellQWork: Double,
    val cellQSleep: Double,
    val driftFromSeedM: Float,
    val explanation: String
)

object SpatialReinforcementEngine {

    private const val PREFS_NAME = "auto_hajri_spatial_rl_v101"
    private const val CELL_SIZE_METERS = 5.0
    private const val MAX_GRID_INDEX = 80 // +/- 400m in 5m increments
    private const val MAX_STORED_VOXELS = 240
    private const val GAMMA_NEIGHBOR = 0.25

    /**
     * Called when a worker or master taps "Lock Location" or on first auto-lock.
     * Treats the coordinate ONLY as a Soft Seed Reference (weight 0.15) if no converged
     * topology exists nearby, or preserves the existing learned topology if within 450m.
     */
    fun registerSoftSeedReference(
        context: Context,
        seedLat: Double,
        seedLng: Double,
        isManualLock: Boolean = true
    ) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existingSeedLat = prefs.getString("seed_lat", null)?.toDoubleOrNull() ?: 0.0
        val existingSeedLng = prefs.getString("seed_lng", null)?.toDoubleOrNull() ?: 0.0
        val existingConvLat = prefs.getString("converged_lat", null)?.toDoubleOrNull() ?: 0.0
        val existingConvLng = prefs.getString("converged_lng", null)?.toDoubleOrNull() ?: 0.0
        val samples = prefs.getInt("reinforced_samples", 0)

        val distFromExisting = if (existingConvLat != 0.0 && existingConvLng != 0.0) {
            distanceMeters(seedLat, seedLng, existingConvLat, existingConvLng)
        } else 99999f

        if (samples >= 4 && distFromExisting <= 400f) {
            // Keep the learned shop-floor centroid! Just update seed reference so we can show drift from gate.
            prefs.edit()
                .putString("seed_lat", seedLat.toString())
                .putString("seed_lng", seedLng.toString())
                .apply()
            return
        }

        // Fresh Soft Seed Anchor (15% initial weight)
        prefs.edit()
            .putString("seed_lat", seedLat.toString())
            .putString("seed_lng", seedLng.toString())
            .putString("converged_lat", seedLat.toString())
            .putString("converged_lng", seedLng.toString())
            .putFloat("kalman_weight_sum", 0.15f)
            .putInt("reinforced_samples", if (existingSeedLat == 0.0) 1 else samples)
            .putLong("seed_locked_ms", System.currentTimeMillis())
            .putBoolean("seed_was_manual", isManualLock)
            .apply()
    }

    /**
     * Core Reinforcement Learning Step:
     * Combines GPS fix + 10-Sensor Industrial Audit + Wi-Fi match to compute reward R_t,
     * updates the Kalman Work-Floor Centroid, updates the 5m x 5m Q-Learning Grid,
     * and returns a SpatialDecision for AttendanceStore.
     */
    fun observeAndEvaluate(
        context: Context,
        store: AttendanceStore,
        location: Location,
        wifiMatched: Boolean
    ): SpatialDecision {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cfg = store.getConfig()

        var seedLat = prefs.getString("seed_lat", null)?.toDoubleOrNull() ?: cfg.lat
        var seedLng = prefs.getString("seed_lng", null)?.toDoubleOrNull() ?: cfg.lng
        if (seedLat == 0.0 && cfg.lat != 0.0) {
            seedLat = cfg.lat
            seedLng = cfg.lng
            registerSoftSeedReference(appCtx, seedLat, seedLng, isManualLock = false)
        }

        var convLat = prefs.getString("converged_lat", null)?.toDoubleOrNull() ?: cfg.lat
        var convLng = prefs.getString("converged_lng", null)?.toDoubleOrNull() ?: cfg.lng
        if (convLat == 0.0) {
            convLat = seedLat
            convLng = seedLng
        }

        val env = WorkEnvironmentClassifier.analyzeEnvironment(appCtx, store, location)
        val distToSeed = distanceMeters(location.latitude, location.longitude, seedLat, seedLng)
        val distToConv = distanceMeters(location.latitude, location.longitude, convLat, convLng)

        val voxelMap = loadVoxelMap(prefs)
        val (gridI, gridJ) = latLngToGridIJ(seedLat, seedLng, location.latitude, location.longitude)

        // Compute RL Sensor Reward R_t in [-1.0, +1.0]
        val speedMps = if (location.hasSpeed()) location.speed else 0f
        val isSleepingRoom = env.darkRoomVeto ||
            (env.isCharging && env.lightLux <= 4.0f && env.vibrationRms < 0.035 && env.score < 42)

        val industrialStrength = (
            (env.score / 100.0) * 0.55 +
            (if (env.vibrationRms >= 0.07) 0.20 else 0.0) +
            (if (env.magneticJitter >= 1.1 || env.magneticMicroTesla >= 54.0) 0.15 else 0.0) +
            (if (wifiMatched) 0.20 else 0.0)
        ).coerceIn(0.0, 1.0)

        val workReward: Double = when {
            isSleepingRoom -> -0.35
            speedMps > 3.2f -> -0.55 // Vehicle / fast road transit outside gate
            distToConv > 450f && distToSeed > 450f -> -0.70
            env.isWorkFloorConfirmed && speedMps <= 1.6f -> (0.35 + 0.65 * industrialStrength).coerceIn(0.35, 1.0)
            wifiMatched && speedMps <= 1.8f -> 0.78
            env.score >= 48 -> 0.25
            else -> -0.15
        }

        val sleepReward: Double = if (isSleepingRoom && distToConv <= 350f) {
            0.85
        } else if (!env.isWorkFloorConfirmed && env.isCharging && env.vibrationRms < 0.04) {
            0.45
        } else {
            0.0
        }

        // Update 5m x 5m Voxel Q-Table if within +/- 400m of seed
        var currentVoxel: SpatialVoxel? = null
        if (abs(gridI) <= MAX_GRID_INDEX && abs(gridJ) <= MAX_GRID_INDEX) {
            val key = "$gridI:$gridJ"
            val existing = voxelMap[key] ?: SpatialVoxel(gridI, gridJ, 0.15, 0.0, 0, 0L)
            val maxNeighborQ = maxNeighborWorkQ(voxelMap, gridI, gridJ)
            val alpha = if (existing.visits < 6) 0.32 else 0.16

            val targetQ = (workReward + GAMMA_NEIGHBOR * maxNeighborQ).coerceIn(-1.0, 1.0)
            existing.qWork = ((1.0 - alpha) * existing.qWork + alpha * targetQ).coerceIn(-1.0, 1.0)
            if (sleepReward > 0.0) {
                existing.qSleep = ((1.0 - alpha) * existing.qSleep + alpha * sleepReward).coerceIn(0.0, 1.0)
            } else if (workReward > 0.50) {
                existing.qSleep = (existing.qSleep * 0.88).coerceIn(0.0, 1.0)
            }
            existing.visits += 1
            existing.lastUpdatedMs = System.currentTimeMillis()
            voxelMap[key] = existing
            currentVoxel = existing
            saveVoxelMap(prefs, voxelMap)
        }

        // Reward-Weighted Kalman Centroid Migration (pulls center from Gate to true Work Floor)
        var samples = prefs.getInt("reinforced_samples", 1)
        var weightSum = prefs.getFloat("kalman_weight_sum", 0.15f).toDouble()

        if (workReward >= 0.38 && !isSleepingRoom && distToSeed <= 380f && location.accuracy <= 65f) {
            val accFactor = (20.0 / max(10.0, location.accuracy.toDouble())).coerceIn(0.25, 1.8)
            val sampleWeight = workReward * accFactor
            val kalmanGain = (sampleWeight / (weightSum + sampleWeight)).coerceIn(0.02, 0.45)

            convLat += kalmanGain * (location.latitude - convLat)
            convLng += kalmanGain * (location.longitude - convLng)
            weightSum = (weightSum + sampleWeight).coerceAtMost(80.0)
            samples += 1

            val driftM = distanceMeters(seedLat, seedLng, convLat, convLng)
            prefs.edit()
                .putString("converged_lat", convLat.toString())
                .putString("converged_lng", convLng.toString())
                .putFloat("kalman_weight_sum", weightSum.toFloat())
                .putInt("reinforced_samples", samples)
                .putFloat("drift_corrected_m", driftM)
                .apply()

            // Self-Heal AttendanceStore duty center silently once confidence builds (>= 3 samples & > 8m shift)
            val moveFromCfg = distanceMeters(cfg.lat, cfg.lng, convLat, convLng)
            if (samples >= 3 && moveFromCfg >= 8f && moveFromCfg <= 320f) {
                store.updateConvergedDutyCoordinatesSilently(convLat, convLng)
            }
        }

        val updatedDistToConv = distanceMeters(location.latitude, location.longitude, convLat, convLng)
        val driftFromSeed = distanceMeters(seedLat, seedLng, convLat, convLng)

        // Dynamic Capture Radius:
        // During early learning (samples < 6), use a wide 300m net so gate-locked workers are caught inside the shed.
        // Once converged, use learned anisotropic ellipse + core voxel hull + configured radius.
        val confidencePct = calculateConfidencePct(samples, voxelMap.values)
        val baseRadius = cfg.radiusMeters
        val dynamicRadius = when {
            wifiMatched -> max(baseRadius + 130f, 280f)
            confidencePct < 45 -> max(baseRadius + 140f, 290f) // Gate-lock discovery buffer
            confidencePct < 75 -> max(baseRadius + 65f, 215f)
            else -> max(baseRadius + 30f, 180f)
        }

        val cellType = currentVoxel?.zoneType() ?: "DISCOVERY"
        val qW = currentVoxel?.qWork ?: 0.20
        val qS = currentVoxel?.qSleep ?: 0.0

        // Check anisotropic shed ellipse membership
        val insideEllipse = isInsideAnisotropicWorkEllipse(
            seedLat, seedLng, convLat, convLng, location.latitude, location.longitude, voxelMap.values, baseRadius
        )
        val effDist = ShiftPolicy.effectiveDistanceMeters(updatedDistToConv, location.accuracy, wifiMatched)

        val vetoedByRoom = (cellType == "COMPANY_ROOM" && isSleepingRoom)
        val vetoedByOutsideRoad = (cellType == "OUTSIDE_NOISE" && currentVoxel != null && currentVoxel.visits >= 4 && updatedDistToConv > baseRadius * 0.75f)

        val insideTopology = when {
            vetoedByRoom || vetoedByOutsideRoad -> false
            cellType == "CORE_WORK_FLOOR" -> true
            insideEllipse && effDist <= dynamicRadius * 1.15f -> true
            effDist <= dynamicRadius -> true
            else -> false
        }

        val explanation = String.format(
            Locale.US,
            "RL Zone: %s (Q=%.2f) · AI Center Drift: +%.0fm from Gate · Dist: %.0fm/%.0fm · Conf: %d%%",
            cellType, qW, driftFromSeed, effDist, dynamicRadius, confidencePct
        )

        prefs.edit()
            .putString("last_rl_summary", explanation)
            .putInt("last_rl_confidence", confidencePct)
            .apply()

        return SpatialDecision(
            insideWorkTopology = insideTopology,
            vetoedByRoomOrNoise = vetoedByRoom || vetoedByOutsideRoad,
            effectiveDistanceToConvergedM = effDist,
            dynamicCaptureRadiusM = dynamicRadius,
            cellZoneType = cellType,
            cellQWork = qW,
            cellQSleep = qS,
            driftFromSeedM = driftFromSeed,
            explanation = explanation
        )
    }

    /**
     * Merges the Federated Multi-Worker Swarm Topology from Firebase (/meta/spatial_swarm_map)
     * so a newly installed worker who locked at the gate immediately snaps to the shop floor
     * learned by existing workers in the same company!
     */
    fun mergeSwarmConsensusFromFirebase(
        context: Context,
        store: AttendanceStore,
        swarmJson: JSONObject
    ): Boolean {
        return runCatching {
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val swarmLat = swarmJson.optDouble("convergedLat", 0.0)
            val swarmLng = swarmJson.optDouble("convergedLng", 0.0)
            val swarmSamples = swarmJson.optInt("totalSamples", 0)
            val swarmContributors = swarmJson.optInt("contributors", 1)
            if (swarmLat == 0.0 || swarmLng == 0.0) return false

            val cfg = store.getConfig()
            val seedLat = prefs.getString("seed_lat", null)?.toDoubleOrNull() ?: cfg.lat
            val seedLng = prefs.getString("seed_lng", null)?.toDoubleOrNull() ?: cfg.lng

            // Verify same company premises (within 650m of worker's seed/gate lock, or if worker hasn't locked yet)
            if (cfg.isSet && distanceMeters(seedLat, seedLng, swarmLat, swarmLng) > 650f) {
                return false
            }

            val localSamples = prefs.getInt("reinforced_samples", 0)
            val localConvLat = prefs.getString("converged_lat", null)?.toDoubleOrNull() ?: swarmLat
            val localConvLng = prefs.getString("converged_lng", null)?.toDoubleOrNull() ?: swarmLng

            // Weighted Swarm Fusion: if swarm has higher experience, snap strongly toward swarm centroid
            val swarmBlend = if (localSamples < 4) 0.85 else 0.45
            val mergedLat = (1.0 - swarmBlend) * localConvLat + swarmBlend * swarmLat
            val mergedLng = (1.0 - swarmBlend) * localConvLng + swarmBlend * swarmLng

            val effSeedLat = if (seedLat != 0.0) seedLat else mergedLat
            val effSeedLng = if (seedLng != 0.0) seedLng else mergedLng
            val driftM = distanceMeters(effSeedLat, effSeedLng, mergedLat, mergedLng)

            val voxelMap = loadVoxelMap(prefs)
            val voxelsArr = swarmJson.optJSONArray("voxels")
            if (voxelsArr != null) {
                for (k in 0 until voxelsArr.length()) {
                    val vo = voxelsArr.optJSONObject(k) ?: continue
                    // Convert swarm voxel lat/lng into local seed grid (i, j)
                    val vLat = vo.optDouble("lat", 0.0)
                    val vLng = vo.optDouble("lng", 0.0)
                    if (vLat == 0.0 || vLng == 0.0) continue
                    val (gi, gj) = latLngToGridIJ(effSeedLat, effSeedLng, vLat, vLng)
                    if (abs(gi) <= MAX_GRID_INDEX && abs(gj) <= MAX_GRID_INDEX) {
                        val key = "$gi:$gj"
                        val sqW = vo.optDouble("qWork", 0.5)
                        val sqS = vo.optDouble("qSleep", 0.0)
                        val cur = voxelMap[key]
                        if (cur == null) {
                            voxelMap[key] = SpatialVoxel(gi, gj, sqW, sqS, vo.optInt("visits", 2), System.currentTimeMillis())
                        } else {
                            cur.qWork = 0.5 * cur.qWork + 0.5 * sqW
                            cur.qSleep = max(cur.qSleep, sqS)
                        }
                    }
                }
                saveVoxelMap(prefs, voxelMap)
            }

            prefs.edit()
                .putString("seed_lat", effSeedLat.toString())
                .putString("seed_lng", effSeedLng.toString())
                .putString("converged_lat", mergedLat.toString())
                .putString("converged_lng", mergedLng.toString())
                .putInt("reinforced_samples", max(localSamples, swarmSamples))
                .putInt("swarm_contributors", max(1, swarmContributors))
                .putFloat("drift_corrected_m", driftM)
                .apply()

            store.updateConvergedDutyCoordinatesSilently(mergedLat, mergedLng)
            true
        }.getOrDefault(false)
    }

    fun buildSwarmExportJson(context: Context, store: AttendanceStore): JSONObject {
        val summary = getTopologySummary(context, store)
        val voxelsJson = JSONArray()
        val topVoxels = summary.voxels
            .filter { it.qWork >= 0.42 || it.qSleep >= 0.55 }
            .sortedByDescending { it.visits }
            .take(80)
        for (v in topVoxels) {
            val (vLat, vLng) = gridIJToLatLng(summary.seedLat, summary.seedLng, v.gridI, v.gridJ)
            voxelsJson.put(
                JSONObject().apply {
                    put("lat", vLat)
                    put("lng", vLng)
                    put("qWork", (v.qWork * 100.0).roundToInt() / 100.0)
                    put("qSleep", (v.qSleep * 100.0).roundToInt() / 100.0)
                    put("visits", v.visits)
                    put("zone", v.zoneType())
                }
            )
        }
        return JSONObject().apply {
            put("seedLat", summary.seedLat)
            put("seedLng", summary.seedLng)
            put("convergedLat", summary.convergedLat)
            put("convergedLng", summary.convergedLng)
            put("driftCorrectedMeters", summary.driftCorrectedMeters.toDouble())
            put("confidencePct", summary.confidencePct)
            put("totalSamples", summary.totalReinforcedSamples)
            put("coreWorkVoxels", summary.coreWorkVoxelCount)
            put("roomVoxels", summary.roomVoxelCount)
            put("shedMajorAxisMeters", summary.shedMajorAxisMeters.toDouble())
            put("shedMinorAxisMeters", summary.shedMinorAxisMeters.toDouble())
            put("shedOrientationDeg", summary.shedOrientationDeg.toDouble())
            put("voxels", voxelsJson)
            put("updatedAt", System.currentTimeMillis())
        }
    }

    fun getTopologySummary(context: Context, store: AttendanceStore? = null): SpatialTopologySummary {
        val appCtx = context.applicationContext
        val attStore = store ?: AttendanceStore(appCtx)
        val cfg = attStore.getConfig()
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        val seedLat = prefs.getString("seed_lat", null)?.toDoubleOrNull()?.takeIf { it != 0.0 } ?: cfg.lat
        val seedLng = prefs.getString("seed_lng", null)?.toDoubleOrNull()?.takeIf { it != 0.0 } ?: cfg.lng
        val convLat = prefs.getString("converged_lat", null)?.toDoubleOrNull()?.takeIf { it != 0.0 } ?: seedLat
        val convLng = prefs.getString("converged_lng", null)?.toDoubleOrNull()?.takeIf { it != 0.0 } ?: seedLng
        val samples = prefs.getInt("reinforced_samples", if (cfg.isSet) 1 else 0)
        val contributors = prefs.getInt("swarm_contributors", 1)

        val voxelMap = loadVoxelMap(prefs)
        val allVoxels = voxelMap.values.toList()
        val coreCount = allVoxels.count { it.zoneType() == "CORE_WORK_FLOOR" }
        val gateCount = allVoxels.count { it.zoneType() == "GATE_BUFFER" }
        val roomCount = allVoxels.count { it.zoneType() == "COMPANY_ROOM" }

        val driftM = if (seedLat != 0.0 && convLat != 0.0) {
            distanceMeters(seedLat, seedLng, convLat, convLng)
        } else 0f

        val (majorM, minorM, angleDeg) = computeAnisotropicEllipseParams(allVoxels, cfg.radiusMeters)
        val confPct = calculateConfidencePct(samples, allVoxels)

        val headline = if (driftM >= 4f) {
            String.format(
                Locale.US,
                "AI Auto-Corrected +%.0fm (Gate Seed ➔ Shop Floor) · %d%% RL Confidence · %d Work Voxels (5×5m)",
                driftM, confPct, max(1, coreCount)
            )
        } else {
            String.format(
                Locale.US,
                "RL Work Floor Locked (%d%% Confidence) · %d Work Voxels (5×5m) · Shed %.0fm×%.0fm",
                confPct, max(1, coreCount), majorM, minorM
            )
        }

        return SpatialTopologySummary(
            seedLat = seedLat,
            seedLng = seedLng,
            convergedLat = convLat,
            convergedLng = convLng,
            driftCorrectedMeters = driftM,
            confidencePct = confPct,
            totalReinforcedSamples = samples,
            coreWorkVoxelCount = coreCount,
            gateBufferVoxelCount = gateCount,
            roomVoxelCount = roomCount,
            shedMajorAxisMeters = majorM,
            shedMinorAxisMeters = minorM,
            shedOrientationDeg = angleDeg,
            swarmContributors = contributors,
            statusHeadline = headline,
            voxels = allVoxels
        )
    }

    private fun calculateConfidencePct(samples: Int, voxels: Collection<SpatialVoxel>): Int {
        val coreVoxels = voxels.count { it.zoneType() == "CORE_WORK_FLOOR" }
        val raw = 38.0 + 61.0 * (1.0 - exp(-(samples * 0.18 + coreVoxels * 0.12)))
        return raw.roundToInt().coerceIn(35, 99)
    }

    private fun maxNeighborWorkQ(map: Map<String, SpatialVoxel>, i: Int, j: Int): Double {
        var best = 0.0
        for (di in -1..1) {
            for (dj in -1..1) {
                if (di == 0 && dj == 0) continue
                val n = map["${i + di}:${j + dj}"] ?: continue
                if (n.qWork > best) best = n.qWork
            }
        }
        return best
    }

    private fun isInsideAnisotropicWorkEllipse(
        seedLat: Double,
        seedLng: Double,
        convLat: Double,
        convLng: Double,
        targetLat: Double,
        targetLng: Double,
        voxels: Collection<SpatialVoxel>,
        baseRadiusM: Float
    ): Boolean {
        val (majorM, minorM, angleDeg) = computeAnisotropicEllipseParams(voxels, baseRadiusM)
        val (dNorth, dEast) = deltaMetersNorthEast(convLat, convLng, targetLat, targetLng)
        val rad = angleDeg * (PI / 180.0)
        val rotX = dEast * cos(rad) + dNorth * sin(rad)
        val rotY = -dEast * sin(rad) + dNorth * cos(rad)
        val normDistSq = (rotX / max(25.0, majorM.toDouble())) * (rotX / max(25.0, majorM.toDouble())) +
            (rotY / max(20.0, minorM.toDouble())) * (rotY / max(20.0, minorM.toDouble()))
        return normDistSq <= 1.15
    }

    private fun computeAnisotropicEllipseParams(
        voxels: Collection<SpatialVoxel>,
        baseRadiusM: Float
    ): Triple<Float, Float, Float> {
        val core = voxels.filter { it.zoneType() == "CORE_WORK_FLOOR" }
        if (core.size < 3) {
            return Triple(baseRadiusM, baseRadiusM * 0.78f, 0f)
        }
        val meanN = core.map { it.gridI * CELL_SIZE_METERS }.average()
        val meanE = core.map { it.gridJ * CELL_SIZE_METERS }.average()
        var varN = 400.0
        var varE = 400.0
        var covNE = 0.0
        for (v in core) {
            val dn = v.gridI * CELL_SIZE_METERS - meanN
            val de = v.gridJ * CELL_SIZE_METERS - meanE
            varN += dn * dn
            varE += de * de
            covNE += dn * de
        }
        varN /= core.size
        varE /= core.size
        covNE /= core.size

        val trace = varE + varN
        val det = varE * varN - covNE * covNE
        val disc = sqrt(max(0.0, (trace * trace) / 4.0 - det))
        val lambda1 = max(100.0, trace / 2.0 + disc)
        val lambda2 = max(64.0, trace / 2.0 - disc)

        val major = (2.45 * sqrt(lambda1)).toFloat().coerceIn(60f, max(baseRadiusM * 1.4f, 240f))
        val minor = (2.45 * sqrt(lambda2)).toFloat().coerceIn(45f, major)
        val thetaRad = 0.5 * atan2(2.0 * covNE, varE - varN)
        val thetaDeg = ((thetaRad * 180.0 / PI).toFloat() + 180f) % 180f
        return Triple(major, minor, thetaDeg)
    }

    private fun latLngToGridIJ(seedLat: Double, seedLng: Double, lat: Double, lng: Double): Pair<Int, Int> {
        val (dNorth, dEast) = deltaMetersNorthEast(seedLat, seedLng, lat, lng)
        val i = (dNorth / CELL_SIZE_METERS).roundToInt()
        val j = (dEast / CELL_SIZE_METERS).roundToInt()
        return i to j
    }

    fun gridIJToLatLng(seedLat: Double, seedLng: Double, i: Int, j: Int): Pair<Double, Double> {
        val dNorth = i * CELL_SIZE_METERS
        val dEast = j * CELL_SIZE_METERS
        val dLat = dNorth / 111_320.0
        val cosLat = cos(seedLat * PI / 180.0).coerceAtLeast(0.1)
        val dLng = dEast / (111_320.0 * cosLat)
        return (seedLat + dLat) to (seedLng + dLng)
    }

    private fun deltaMetersNorthEast(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Pair<Double, Double> {
        val dNorth = (lat2 - lat1) * 111_320.0
        val cosLat = cos(((lat1 + lat2) * 0.5) * PI / 180.0).coerceAtLeast(0.1)
        val dEast = (lng2 - lng1) * 111_320.0 * cosLat
        return dNorth to dEast
    }

    private fun distanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Float {
        val res = FloatArray(1)
        Location.distanceBetween(lat1, lng1, lat2, lng2, res)
        return res[0]
    }

    private fun loadVoxelMap(prefs: android.content.SharedPreferences): MutableMap<String, SpatialVoxel> {
        val raw = prefs.getString("voxels_json", null) ?: return linkedMapOf()
        val map = linkedMapOf<String, SpatialVoxel>()
        runCatching {
            val arr = JSONArray(raw)
            for (k in 0 until arr.length()) {
                val o = arr.optJSONObject(k) ?: continue
                val gi = o.optInt("i", 0)
                val gj = o.optInt("j", 0)
                map["$gi:$gj"] = SpatialVoxel(
                    gridI = gi,
                    gridJ = gj,
                    qWork = o.optDouble("qW", 0.1),
                    qSleep = o.optDouble("qS", 0.0),
                    visits = o.optInt("v", 1),
                    lastUpdatedMs = o.optLong("t", 0L)
                )
            }
        }
        return map
    }

    fun clearLearnedTopology(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }

    private fun saveVoxelMap(prefs: android.content.SharedPreferences, map: Map<String, SpatialVoxel>) {
        val sorted = map.values
            .sortedWith(compareByDescending<SpatialVoxel> { it.visits }.thenByDescending { it.lastUpdatedMs })
            .take(MAX_STORED_VOXELS)
        val arr = JSONArray()
        for (v in sorted) {
            arr.put(
                JSONObject().apply {
                    put("i", v.gridI)
                    put("j", v.gridJ)
                    put("qW", (v.qWork * 1000.0).roundToInt() / 1000.0)
                    put("qS", (v.qSleep * 1000.0).roundToInt() / 1000.0)
                    put("v", v.visits)
                    put("t", v.lastUpdatedMs)
                }
            )
        }
        prefs.edit().putString("voxels_json", arr.toString()).apply()
    }
}
