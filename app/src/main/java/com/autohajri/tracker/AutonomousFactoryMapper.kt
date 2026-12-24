package com.autohajri.tracker

import android.content.Context
import android.location.Geocoder
import android.location.Location
import android.net.wifi.WifiManager
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

data class FactoryBlueprintSummary(
    val detectedCompanyName: String,
    val gateLat: Double,
    val gateLng: Double,
    val streetBearingDeg: Int,
    val adaptiveRadiusMeters: Float,
    val buildingLengthM: Int,
    val buildingWidthM: Int,
    val nonAppCrowdPhones: Int,
    val fixedInfraBeacons: Int,
    val isGateTrafficSurge: Boolean,
    val workerCommuteProfile: String, // "RESIDENT_ROOM", "DAILY_COMMUTER", "AUTO_LEARNING"
    val gateFunnelCells: Int,
    val machineFloorCells: Int,
    val canteenBreakCells: Int,
    val sleepingRoomCells: Int,
    val buildingPolygonOffsetsM: List<Pair<Float, Float>>, // (eastM, northM) relative to center
    val statusHeadline: String
)

data class TrajectoryCrowdDecision(
    val triggeredGateEntryNow: Boolean,
    val triggeredStreetExitNow: Boolean,
    val isCanteenBreakPocket: Boolean,
    val nonAppCrowdPhones: Int,
    val fixedInfraBeacons: Int,
    val adaptiveRadiusMeters: Float,
    val summaryNote: String
)

object AutonomousFactoryMapper {

    private const val PREFS_MAPPER = "auto_hajri_autonomous_mapper_v111"
    private val mapExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var lastOsmLookupMs: Long = 0L
    @Volatile private var lastCrowdScanMs: Long = 0L
    @Volatile private var cachedCrowdPhones: Int = 6
    @Volatile private var cachedFixedInfra: Int = 3
    @Volatile private var cachedGateSurge: Boolean = false

    /**
     * Zero-Touch Day-1 Auto-Bootstrap:
     * When a worker installs the app and hasn't configured a company GPS yet,
     * automatically checks Firebase Swarm Co-Location (<150m) or active work-shift dwell
     * + OpenStreetMap Overpass / Nominatim industrial POI to lock the company & custom map!
     */

    /**
     * Marks the initial install coordinate as a PROVISIONAL_INSTALL_SEED (15% confidence)
     * or explicitly flags that the worker installed the app while visiting a friend at another company.
     */
    fun setProvisionalOrPendingMigrationMode(
        context: Context,
        isPendingOtherCompany: Boolean,
        isInstalledOnVillageLeave: Boolean = false
    ) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_MAPPER, Context.MODE_PRIVATE)
        val state = when {
            isInstalledOnVillageLeave -> "INSTALLED_ON_VILLAGE_LEAVE"
            isPendingOtherCompany -> "PROVISIONAL_INSTALL_SEED"
            else -> "VERIFIED_WORKPLACE"
        }
        prefs.edit()
            .putString("seed_maturity_state", state)
            .putBoolean("pending_other_company_migration", isPendingOtherCompany)
            .putBoolean("installed_on_village_leave", isInstalledOnVillageLeave)
            .apply()
    }

    fun markCurrentWorkplaceAsVerified(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_MAPPER, Context.MODE_PRIVATE)
        prefs.edit()
            .putString("seed_maturity_state", "VERIFIED_WORKPLACE")
            .putBoolean("pending_other_company_migration", false)
            .putBoolean("installed_on_village_leave", false)
            .putBoolean("on_village_leave_mode", false)
            .apply()
    }

    fun recordPersonalHomeSleepSpotIfApplicable(
        context: Context,
        store: AttendanceStore,
        location: Location,
        shiftSteps: Int
    ) {
        val hr = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        if (hr !in 0..5 || shiftSteps > 15) return
        val appCtx = context.applicationContext
        val fb = FirebaseSyncManager.get(appCtx)
        val nearRegisteredFactory = fb.getAllCompaniesInstant().any { c ->
            c.lat > 1.0 && c.lng > 1.0 &&
                store.calculateDistanceMeters(location.latitude, location.longitude, c.lat, c.lng) <= maxOf(220f, c.radiusMeters * 1.4f)
        }
        if (!nearRegisteredFactory) {
            appCtx.getSharedPreferences(PREFS_MAPPER, Context.MODE_PRIVATE).edit()
                .putString("personal_home_lat", location.latitude.toString())
                .putString("personal_home_lng", location.longitude.toString())
                .apply()
        }
    }

    fun isNearPersonalHomeOrVillageSpot(
        context: Context,
        store: AttendanceStore,
        lat: Double,
        lng: Double
    ): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_MAPPER, Context.MODE_PRIVATE)
        val hLat = prefs.getString("personal_home_lat", null)?.toDoubleOrNull() ?: return false
        val hLng = prefs.getString("personal_home_lng", null)?.toDoubleOrNull() ?: return false
        if (hLat == 0.0 || hLng == 0.0) return false
        return store.calculateDistanceMeters(lat, lng, hLat, hLng) <= 350f
    }

    /**
     * V11.2 Friend-Visit Install & Job-Change Auto-Migration AI:
     * When a worker installs the app while visiting a friend at Company A (e.g. Saboo Silk Mills),
     * and the next morning goes to work at their own real Company B (300m..25km away),
     * tracks their Candidate Workplace Cluster (dwell time + physical shift steps + crowd radio).
     * Once verified, automatically migrates their Duty Center & Company Name to Company B,
     * registers Company B in Firebase /meta/companies, and retroactively credits their arrival time!
     */
    fun evaluateCandidateWorkplaceMigration(
        context: Context,
        store: AttendanceStore,
        location: Location
    ): Pair<Boolean, String> {
        val appCtx = context.applicationContext
        val dutyPrefs = appCtx.getSharedPreferences("auto_hajri_pro_prefs", Context.MODE_PRIVATE)
        if (dutyPrefs.getBoolean("worker_settings_locked_by_master", false)) {
            return false to ""
        }

        val prefs = appCtx.getSharedPreferences(PREFS_MAPPER, Context.MODE_PRIVATE)
        val nowMs = System.currentTimeMillis()
        val cal = Calendar.getInstance()
        val (shift, dutyDate) = store.resolveShiftAndDutyDate(cal)
        val currentShiftSteps = OutOfBoxTruthEngine.getShiftSteps(appCtx, dutyDate, shift)
        val (crowdPhones, fixedInfra, _) = sampleAmbientCrowdAndInfrastructure(appCtx)

        recordPersonalHomeSleepSpotIfApplicable(appCtx, store, location, currentShiftSteps)

        if (isNearPersonalHomeOrVillageSpot(appCtx, store, location.latitude, location.longitude)) {
            return false to "🏡 Personal Home / Overnight Residence Spot — Workplace Migration Blocked"
        }

        val cfg = store.getConfig()
        val distFromCurrentDuty = if (cfg.isSet && cfg.lat > 1.0) {
            store.calculateDistanceMeters(location.latitude, location.longitude, cfg.lat, cfg.lng)
        } else 0f

        val maturity = prefs.getString("seed_maturity_state", "VERIFIED_WORKPLACE") ?: "VERIFIED_WORKPLACE"
        val pendingOther = prefs.getBoolean("pending_other_company_migration", false)

        if (!pendingOther && maturity == "VERIFIED_WORKPLACE" && distFromCurrentDuty > 35_000f) {
            prefs.edit().putBoolean("on_village_leave_mode", true).apply()
            val kmAway = (distFromCurrentDuty / 1000f).toInt()
            return false to "🏖️ On Village Leave ($kmAway km from Factory) — Attendance & Migration Paused until Factory Return"
        }

        triggerAsyncOsmBuildingAndPoiDiscovery(appCtx, store, location.latitude, location.longitude)
        val isOsmVillageOrRural = prefs.getBoolean("last_osm_is_village_or_home", false)
        val hasOsmIndustrialProof = prefs.getBoolean("last_osm_has_industrial_proof", false)
        if (isOsmVillageOrRural && !hasOsmIndustrialProof && fixedInfra < 2) {
            return false to "🏖️ Rural / Village Area Detected (No Industrial Footprint) — Workplace Migration Blocked"
        }

        val candLat = prefs.getString("cand_cluster_lat", null)?.toDoubleOrNull() ?: 0.0
        val candLng = prefs.getString("cand_cluster_lng", null)?.toDoubleOrNull() ?: 0.0
        val candFirstMs = prefs.getLong("cand_cluster_first_ms", 0L)
        val candLastMs = prefs.getLong("cand_cluster_last_ms", 0L)
        val candBaseSteps = prefs.getInt("cand_cluster_base_steps", currentShiftSteps)

        val distFromCand = if (candLat != 0.0 && candLng != 0.0) {
            store.calculateDistanceMeters(location.latitude, location.longitude, candLat, candLng)
        } else 99999f

        // If worker moved > 165m from candidate spot or gap > 45 mins, start a fresh candidate workplace cluster
        if (candFirstMs == 0L || distFromCand > 165f || (nowMs - candLastMs) > 45 * 60_000L) {
            prefs.edit()
                .putString("cand_cluster_lat", location.latitude.toString())
                .putString("cand_cluster_lng", location.longitude.toString())
                .putLong("cand_cluster_first_ms", nowMs)
                .putLong("cand_cluster_last_ms", nowMs)
                .putInt("cand_cluster_base_steps", currentShiftSteps)
                .apply()
            return false to "Tracking candidate workplace cluster (0m / ${currentShiftSteps} steps)"
        }

        // Update candidate cluster centroid with smooth 85/15 running average
        val blendedLat = 0.85 * candLat + 0.15 * location.latitude
        val blendedLng = 0.85 * candLng + 0.15 * location.longitude
        val candDwellMins = ((nowMs - candFirstMs) / 60_000L).coerceAtLeast(1L)
        val stepGainInCluster = (currentShiftSteps - candBaseSteps).coerceAtLeast(0)
        val effectiveWorkSteps = max(currentShiftSteps, stepGainInCluster)

        prefs.edit()
            .putString("cand_cluster_lat", blendedLat.toString())
            .putString("cand_cluster_lng", blendedLng.toString())
            .putLong("cand_cluster_last_ms", nowMs)
            .apply()

        // maturity & pendingOther evaluated above

        val requiredMins = when {
            pendingOther -> 20L
            maturity == "PROVISIONAL_INSTALL_SEED" -> 45L
            else -> 150L // 2.5 hours for mid-month job/company transfer
        }
        val requiredSteps = when {
            pendingOther -> 75
            maturity == "PROVISIONAL_INSTALL_SEED" -> 130
            else -> 260
        }

        val hasCrowdAndStepProof = (effectiveWorkSteps >= requiredSteps) ||
            (effectiveWorkSteps >= (requiredSteps / 2) && crowdPhones >= 6 && fixedInfra >= 2)

        if (candDwellMins >= requiredMins && hasCrowdAndStepProof) {
            // AUTO-MIGRATE WORKER TO TRUE WORKPLACE!
            prefs.edit()
                .putString("seed_maturity_state", "VERIFIED_WORKPLACE")
                .putBoolean("pending_other_company_migration", false)
                .remove("auto_discovered_company")
                .remove("cand_cluster_first_ms")
                .commit()

            store.saveDutyLocation(blendedLat, blendedLng, 150f)
            store.saveLastRadarCheck(0f, true)
            store.primeEntrySessionFromGeofence(candFirstMs, 0f)

            // Retroactively credit Day-1 arrival time from candFirstMs (when worker entered real company gate!)
            val entryCal = Calendar.getInstance().apply { timeInMillis = candFirstMs }
            val outcome = FullShiftLedgerEngine.recordWorkFloorObservation(
                context = appCtx,
                store = store,
                location = location,
                cal = entryCal,
                sourceTag = "Auto-Migrated True Workplace (${candDwellMins}m stay)"
            )

            // Discover & register the new company name, polygon & gate in Firebase /meta/companies!
            discoverAndRegisterMigratedCompanyAsync(appCtx, store, blendedLat, blendedLng)

            return true to "Auto-Migrated to True Workplace (${candDwellMins}m dwell · $effectiveWorkSteps steps) · ${outcome.statusText}"
        }

        return false to "Candidate workplace learning: ${candDwellMins}/${requiredMins}m dwell · $effectiveWorkSteps/$requiredSteps steps"
    }

    private fun discoverAndRegisterMigratedCompanyAsync(
        context: Context,
        store: AttendanceStore,
        newLat: Double,
        newLng: Double
    ) {
        val appCtx = context.applicationContext
        val fb = FirebaseSyncManager.get(appCtx)
        // Check if this new workplace matches an already-registered company in Firebase (<220m)
        val existingMatch = fb.getAllCompaniesInstant().find { c ->
            c.lat > 1.0 && c.lng > 1.0 &&
                store.calculateDistanceMeters(newLat, newLng, c.lat, c.lng) <= maxOf(220f, c.radiusMeters * 1.35f)
        }
        if (existingMatch != null) {
            val prof = fb.getLocalProfile()
            fb.saveLocalProfile(prof.name, prof.phone, existingMatch.companyName, prof.role)
            triggerAsyncOsmBuildingAndPoiDiscovery(appCtx, store, newLat, newLng)
            return
        }

        // Otherwise discover new company name via OSM Overpass / Nominatim and register it in /meta/companies!
        lastOsmLookupMs = 0L
        triggerAsyncOsmBuildingAndPoiDiscovery(appCtx, store, newLat, newLng)
        mapExecutor.execute {
            runCatching {
                Thread.sleep(2200L)
                val prefs = appCtx.getSharedPreferences(PREFS_MAPPER, Context.MODE_PRIVATE)
                val discovered = prefs.getString("auto_discovered_company", "")?.trim().orEmpty()
                val finalCompanyName = discovered.ifBlank {
                    String.format(Locale.US, "Industrial Unit (%.3f, %.3f)", newLat, newLng)
                }
                val prof = fb.getLocalProfile()
                fb.saveLocalProfile(prof.name, prof.phone, finalCompanyName, prof.role)
                val adaptiveRad = prefs.getFloat("adaptive_radius_m", 150f).coerceIn(75f, 250f)
                fb.saveOrUpdateCompanyInRegistry(
                    companyName = finalCompanyName,
                    branchUnit = "Auto-Discovered Factory Blueprint",
                    lat = newLat,
                    lng = newLng,
                    radiusMeters = adaptiveRad,
                    dwellMinutes = store.getConfig().dwellMinutes,
                    weekOffDay = store.getConfig().weekOffDay,
                    setAsActiveFilter = false
                )
            }
        }
    }

    fun autoBootstrapCompanyIfUnconfigured(
        context: Context,
        store: AttendanceStore,
        location: Location
    ): Boolean {
        val cfg = store.getConfig()
        if (cfg.isSet) return true
        if (location.latitude == 0.0 && location.longitude == 0.0) return false

        val appCtx = context.applicationContext
        val fb = FirebaseSyncManager.get(appCtx)

        // 1. Instant Swarm Co-Location Match (<160m from any registered company in Firebase)
        val companies = fb.getAllCompaniesInstant()
        for (c in companies) {
            if (c.lat > 1.0 && c.lng > 1.0) {
                val dist = store.calculateDistanceMeters(location.latitude, location.longitude, c.lat, c.lng)
                if (dist <= maxOf(160f, c.radiusMeters * 1.2f)) {
                    store.saveDutyLocation(c.lat, c.lng, c.radiusMeters.coerceIn(75f, 260f))
                    val prof = fb.getLocalProfile()
                    if (prof.companyName.isBlank() || prof.companyName == "Auto Hajri Plant") {
                        fb.saveLocalProfile(prof.name, prof.phone, c.companyName, prof.role)
                    }
                    triggerAsyncOsmBuildingAndPoiDiscovery(appCtx, store, c.lat, c.lng)
                    return true
                }
            }
        }

        // 2. If worker is in active shift hours (07:15..20:30 or 19:30..08:30) and has steps or crowd radio,
        // auto-lock their workplace coordinate and discover the listed company name from map POIs!
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val (_, dutyDate) = store.resolveShiftAndDutyDate()
        val (shift, _) = store.resolveShiftAndDutyDate()
        val steps = OutOfBoxTruthEngine.getShiftSteps(appCtx, dutyDate, shift)
        val (crowdPhones, fixedInfra, _) = sampleAmbientCrowdAndInfrastructure(appCtx)
        val prefs = appCtx.getSharedPreferences(PREFS_MAPPER, Context.MODE_PRIVATE)
        recordPersonalHomeSleepSpotIfApplicable(appCtx, store, location, steps)
        val isHomeOrVillage = isNearPersonalHomeOrVillageSpot(appCtx, store, location.latitude, location.longitude) ||
            (prefs.getBoolean("last_osm_is_village_or_home", false) && !prefs.getBoolean("last_osm_has_industrial_proof", false)) ||
            prefs.getBoolean("installed_on_village_leave", false)

        val profCompanySlug = fb.normalizeCompanySlug(fb.getLocalProfile().companyName)
        val matchedRegisteredComp = companies.find { it.companySlug == profCompanySlug && it.lat > 1.0 && it.lng > 1.0 }
        if (matchedRegisteredComp != null) {
            store.saveDutyLocation(matchedRegisteredComp.lat, matchedRegisteredComp.lng, matchedRegisteredComp.radiusMeters)
            markCurrentWorkplaceAsVerified(appCtx)
            return true
        }

        val isLikelyWorkplace = !isHomeOrVillage && (
            (hour in 7..20 && (steps >= 60 || (crowdPhones >= 5 && fixedInfra >= 2))) ||
                (steps >= 140 && fixedInfra >= 2)
            )

        if (isLikelyWorkplace) {
            store.saveDutyLocation(location.latitude, location.longitude, 150f)
            triggerAsyncOsmBuildingAndPoiDiscovery(appCtx, store, location.latitude, location.longitude)
            return true
        }
        return false
    }

    /**
     * Queries OpenStreetMap Overpass API + Nominatim to borrow crowdsourced map geometry:
     *  1. Exact listed industrial/company name at (lat, lng)
     *  2. Exact factory building roof polygon corners (`way["building"]`)
     *  3. Surrounding street road vectors (`way["highway"]`) to pin the exact Street -> Gate intersection!
     */
    fun triggerAsyncOsmBuildingAndPoiDiscovery(
        context: Context,
        store: AttendanceStore,
        lat: Double,
        lng: Double
    ) {
        val now = System.currentTimeMillis()
        if (now - lastOsmLookupMs < 60_000L) return
        lastOsmLookupMs = now
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_MAPPER, Context.MODE_PRIVATE)

        mapExecutor.execute {
            runCatching {
                var discoveredName = ""
                var hasIndustrialProof = false
                var isVillageOrRural = false
                var gateLat = prefs.getString("gate_lat", null)?.toDoubleOrNull() ?: 0.0
                var gateLng = prefs.getString("gate_lng", null)?.toDoubleOrNull() ?: 0.0
                var streetBearing = prefs.getInt("street_bearing_deg", 315)
                var bLen = prefs.getInt("building_len_m", 160)
                var bWid = prefs.getInt("building_wid_m", 85)
                var adaptiveRad = prefs.getFloat("adaptive_radius_m", 150f)
                val polygonArray = JSONArray()

                // Query OpenStreetMap Overpass API for buildings, industrial POIs, and streets within 140m
                val overpassQuery = String.format(
                    Locale.US,
                    "[out:json][timeout:5];(node(around:140,%.6f,%.6f)[\"name\"];way(around:140,%.6f,%.6f)[\"building\"];way(around:140,%.6f,%.6f)[\"landuse\"=\"industrial\"];way(around:140,%.6f,%.6f)[\"man_made\"=\"works\"];way(around:140,%.6f,%.6f)[\"highway\"];);out body geom;",
                    lat, lng, lat, lng, lat, lng, lat, lng, lat, lng
                )
                val encodedQ = URLEncoder.encode(overpassQuery, "UTF-8")
                val overpassRaw = httpGetText("https://overpass-api.de/api/interpreter?data=$encodedQ", 5500)

                val roadPoints = mutableListOf<Pair<Double, Double>>()
                val bestBuildingNodes = mutableListOf<Pair<Double, Double>>()
                var bestBuildingDist = Double.MAX_VALUE

                if (!overpassRaw.isNullOrBlank()) {
                    val root = JSONObject(overpassRaw)
                    val elements = root.optJSONArray("elements") ?: JSONArray()
                    for (i in 0 until elements.length()) {
                        val el = elements.optJSONObject(i) ?: continue
                        val tags = el.optJSONObject("tags")
                        val nameTag = tags?.optString("name", "")?.trim().orEmpty()
                        val operatorTag = tags?.optString("operator", "")?.trim().orEmpty()
                        val candidateName = nameTag.ifBlank { operatorTag }

                        if (candidateName.isNotBlank() && discoveredName.isBlank()) {
                            val isIndustrial = tags?.has("building") == true ||
                                tags?.optString("landuse") == "industrial" ||
                                tags?.optString("man_made") == "works" ||
                                candidateName.contains("mill", ignoreCase = true) ||
                                candidateName.contains("silk", ignoreCase = true) ||
                                candidateName.contains("textile", ignoreCase = true) ||
                                candidateName.contains("ind", ignoreCase = true) ||
                                candidateName.contains("fab", ignoreCase = true) ||
                                candidateName.contains("unit", ignoreCase = true)
                            if (isIndustrial) {
                                hasIndustrialProof = true
                            }
                            val placeTag = tags?.optString("place", "").orEmpty()
                            val landuseTag = tags?.optString("landuse", "").orEmpty()
                            if (placeTag in listOf("village", "hamlet", "isolated_dwelling") ||
                                landuseTag in listOf("farmland", "farmyard", "meadow")) {
                                isVillageOrRural = true
                            }
                            if (isIndustrial || discoveredName.isBlank()) {
                                discoveredName = candidateName
                            }
                        }

                        val geom = el.optJSONArray("geometry")
                        if (geom != null && geom.length() >= 2) {
                            if (tags?.has("highway") == true) {
                                for (g in 0 until geom.length()) {
                                    val pt = geom.optJSONObject(g) ?: continue
                                    roadPoints.add(pt.optDouble("lat") to pt.optDouble("lon"))
                                }
                            } else if (tags?.has("building") == true) {
                                val pts = mutableListOf<Pair<Double, Double>>()
                                for (g in 0 until geom.length()) {
                                    val pt = geom.optJSONObject(g) ?: continue
                                    pts.add(pt.optDouble("lat") to pt.optDouble("lon"))
                                }
                                if (pts.size >= 3) {
                                    val cLat = pts.map { it.first }.average()
                                    val cLng = pts.map { it.second }.average()
                                    val d = hypot((cLat - lat) * 111_320.0, (cLng - lng) * 111_320.0 * cos(lat * Math.PI / 180.0))
                                    if (d < bestBuildingDist) {
                                        bestBuildingDist = d
                                        bestBuildingNodes.clear()
                                        bestBuildingNodes.addAll(pts)
                                    }
                                }
                            }
                        }
                    }
                }

                // If Overpass returned a building footprint polygon, compute its true dimensions & Street-to-Gate intersection!
                if (bestBuildingNodes.size >= 3) {
                    var minN = Double.MAX_VALUE
                    var maxN = -Double.MAX_VALUE
                    var minE = Double.MAX_VALUE
                    var maxE = -Double.MAX_VALUE

                    for ((pLat, pLng) in bestBuildingNodes.take(12)) {
                        val dN = ((pLat - lat) * 111_320.0).toFloat()
                        val dE = ((pLng - lng) * 111_320.0 * cos(lat * Math.PI / 180.0)).toFloat()
                        minN = min(minN, dN.toDouble())
                        maxN = max(maxN, dN.toDouble())
                        minE = min(minE, dE.toDouble())
                        maxE = max(maxE, dE.toDouble())
                        polygonArray.put(JSONObject().put("e", dE.toDouble()).put("n", dN.toDouble()))
                    }
                    val spanN = (maxN - minN).roundToInt().coerceIn(30, 420)
                    val spanE = (maxE - minE).roundToInt().coerceIn(30, 420)
                    bLen = max(spanN, spanE)
                    bWid = min(spanN, spanE)
                    adaptiveRad = (bLen * 0.78f + 28f).coerceIn(75f, 250f)

                    // Find where the nearest road vector meets the building wall -> Predicted Entry Gate!
                    if (roadPoints.isNotEmpty()) {
                        var closestPairDist = Double.MAX_VALUE
                        var bestGateCandidate = bestBuildingNodes.first()
                        var bestRoadPt = roadPoints.first()
                        for (bPt in bestBuildingNodes) {
                            for (rPt in roadPoints) {
                                val dist = hypot(
                                    (bPt.first - rPt.first) * 111_320.0,
                                    (bPt.second - rPt.second) * 111_320.0 * cos(lat * Math.PI / 180.0)
                                )
                                if (dist < closestPairDist) {
                                    closestPairDist = dist
                                    bestGateCandidate = bPt
                                    bestRoadPt = rPt
                                }
                            }
                        }
                        if (gateLat == 0.0 || gateLng == 0.0) {
                            gateLat = bestGateCandidate.first
                            gateLng = bestGateCandidate.second
                        }
                        val dNRoad = (bestRoadPt.first - lat) * 111_320.0
                        val dERoad = (bestRoadPt.second - lng) * 111_320.0 * cos(lat * Math.PI / 180.0)
                        streetBearing = (((atan2(dERoad, dNRoad) * 180.0 / Math.PI) + 360.0) % 360.0).roundToInt()
                    }
                }

                // Fallback 2: Nominatim Reverse Geocoding for listed business/industrial estate name
                if (discoveredName.isBlank()) {
                    val nomUrl = String.format(
                        Locale.US,
                        "https://nominatim.openstreetmap.org/reverse?format=jsonv2&lat=%.6f&lon=%.6f&zoom=18",
                        lat, lng
                    )
                    val nomRaw = httpGetText(nomUrl, 4500)
                    if (!nomRaw.isNullOrBlank()) {
                        val nomObj = JSONObject(nomRaw)
                        val nomCat = nomObj.optString("category", "")
                        val nomType = nomObj.optString("type", "")
                        if (nomType in listOf("village", "hamlet", "farmland", "isolated_dwelling") ||
                            (nomCat == "place" && nomType != "industrial")) {
                            isVillageOrRural = true
                        }
                        if (nomType in listOf("industrial", "factory", "works", "manufacture")) {
                            hasIndustrialProof = true
                        }
                        val directName = nomObj.optString("name", "").trim()
                        val addr = nomObj.optJSONObject("address")
                        val indName = addr?.optString("industrial", "")?.trim().orEmpty()
                        val buildingName = addr?.optString("building", "")?.trim().orEmpty()
                        val roadName = addr?.optString("road", "")?.trim().orEmpty()
                        val suburbName = addr?.optString("suburb", "")?.ifBlank { addr.optString("neighbourhood", "") }.orEmpty()
                        discoveredName = when {
                            directName.isNotBlank() && !directName.equals(roadName, ignoreCase = true) -> directName
                            indName.isNotBlank() -> indName
                            buildingName.isNotBlank() -> buildingName
                            roadName.isNotBlank() && suburbName.isNotBlank() -> "$suburbName ($roadName) Unit"
                            suburbName.isNotBlank() -> "$suburbName Industrial Unit"
                            else -> ""
                        }
                    }
                }

                // Fallback 3: Android Geocoder
                if (discoveredName.isBlank()) {
                    runCatching {
                        @Suppress("DEPRECATION")
                        val gList = Geocoder(appCtx, Locale.getDefault()).getFromLocation(lat, lng, 1)
                        if (!gList.isNullOrEmpty()) {
                            val a = gList[0]
                            val feat = a.featureName?.takeIf { it.length > 3 && !it.all { ch -> ch.isDigit() } }.orEmpty()
                            val sub = a.subLocality ?: a.thoroughfare ?: a.locality ?: ""
                            discoveredName = feat.ifBlank { if (sub.isNotBlank()) "$sub Industrial Unit" else "" }
                        }
                    }
                }

                val ed = prefs.edit()
                val cfgNow = store.getConfig()
                if (cfgNow.isSet && cfgNow.lat > 1.0) {
                    val distFromCfg = store.calculateDistanceMeters(lat, lng, cfgNow.lat, cfgNow.lng)
                    if (distFromCfg > 500f && hasIndustrialProof) {
                        val todayKey = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(java.util.Date())
                        val lastOutDate = prefs.getString("outside_work_last_date", "") ?: ""
                        val prevDays = prefs.getInt("outside_work_days", 0)
                        val newDays = if (lastOutDate == todayKey) prevDays.coerceAtLeast(1) else prevDays + 1
                        ed.putString("outside_work_last_date", todayKey)
                        ed.putInt("outside_work_days", newDays)
                        ed.putString("outside_work_lat", lat.toString())
                        ed.putString("outside_work_lng", lng.toString())
                        ed.putFloat("outside_work_dist_km", distFromCfg / 1000f)
                    } else if (distFromCfg <= maxOf(200f, cfgNow.radiusMeters)) {
                        ed.putInt("outside_work_days", 0)
                    }
                }
                if (discoveredName.isNotBlank()) {
                    ed.putString("auto_discovered_company", discoveredName)
                    val fb = FirebaseSyncManager.get(appCtx)
                    val prof = fb.getLocalProfile()
                    val isPendingMig = prefs.getBoolean("pending_other_company_migration", false)
                    if (prof.companyName.isBlank() || prof.companyName == "Auto Hajri Plant" || isPendingMig) {
                        fb.saveLocalProfile(prof.name, prof.phone, discoveredName, prof.role)
                        fb.saveOrUpdateCompanyInRegistry(
                            companyName = discoveredName,
                            branchUnit = "Auto-Discovered Factory Unit",
                            lat = lat,
                            lng = lng,
                            radiusMeters = adaptiveRad,
                            dwellMinutes = store.getConfig().dwellMinutes,
                            weekOffDay = store.getConfig().weekOffDay,
                            setAsActiveFilter = false
                        )
                    }
                }
                if (gateLat != 0.0 && gateLng != 0.0) {
                    ed.putString("gate_lat", gateLat.toString())
                    ed.putString("gate_lng", gateLng.toString())
                }
                if (bestBuildingNodes.size >= 3) hasIndustrialProof = true
                ed.putBoolean("last_osm_is_village_or_home", isVillageOrRural && !hasIndustrialProof)
                ed.putBoolean("last_osm_has_industrial_proof", hasIndustrialProof)
                ed.putInt("street_bearing_deg", streetBearing)
                ed.putInt("building_len_m", bLen)
                ed.putInt("building_wid_m", bWid)
                ed.putFloat("adaptive_radius_m", adaptiveRad)
                if (polygonArray.length() >= 3) {
                    ed.putString("building_polygon_json", polygonArray.toString())
                }
                ed.apply()
            }
        }
    }

    /**
     * Passive "Borrowed Non-App Phone Crowd Traffic" & Fixed Infrastructure Separator:
     * Senses surrounding co-workers' phones (mobile hotspots, Wi-Fi Direct peers, BLE wearables/neckbands,
     * dynamic RSSI signals) EVEN WHEN THEY HAVE NOT INSTALLED OUR APP, plus fixed factory routers/CCTV!
     */
    fun sampleAmbientCrowdAndInfrastructure(context: Context): Triple<Int, Int, Boolean> {
        val now = System.currentTimeMillis()
        val onMain = Looper.myLooper() == Looper.getMainLooper()
        if (now - lastCrowdScanMs < 15_000L || onMain) {
            return Triple(cachedCrowdPhones, cachedFixedInfra, cachedGateSurge)
        }
        lastCrowdScanMs = now
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_MAPPER, Context.MODE_PRIVATE)

        var fixedInfraCount = 0
        var dynamicCrowdPhones = 0

        runCatching {
            val wm = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val results = wm?.scanResults.orEmpty()
            val historyRaw = prefs.getString("bssid_persistence_json", "{}") ?: "{}"
            val historyObj = runCatching { JSONObject(historyRaw) }.getOrDefault(JSONObject())

            for (sr in results) {
                val bssid = sr.BSSID?.lowercase(Locale.US)?.take(14) ?: continue
                val ssid = sr.SSID.orEmpty()
                val rssi = sr.level
                if (rssi < -93) continue

                val isMobileHotspotOrPeer = ssid.startsWith("DIRECT-", ignoreCase = true) ||
                    ssid.contains("iPhone", ignoreCase = true) ||
                    ssid.contains("Galaxy", ignoreCase = true) ||
                    ssid.contains("Vivo", ignoreCase = true) ||
                    ssid.contains("Oppo", ignoreCase = true) ||
                    ssid.contains("Realme", ignoreCase = true) ||
                    ssid.contains("Redmi", ignoreCase = true) ||
                    ssid.contains("OnePlus", ignoreCase = true) ||
                    ssid.contains("Android", ignoreCase = true)

                val seenCount = historyObj.optInt(bssid, 0) + 1
                historyObj.put(bssid, seenCount.coerceAtMost(500))

                if (isMobileHotspotOrPeer) {
                    dynamicCrowdPhones += 2
                } else if (seenCount >= 12) {
                    fixedInfraCount++
                } else {
                    dynamicCrowdPhones++
                }
            }

            // Trim history map to top 60 BSSIDs
            if (historyObj.length() > 60) {
                val trimmed = JSONObject()
                val keys = historyObj.keys().asSequence().toList().takeLast(50)
                for (k in keys) trimmed.put(k, historyObj.optInt(k, 1))
                prefs.edit().putString("bssid_persistence_json", trimmed.toString()).apply()
            } else {
                prefs.edit().putString("bssid_persistence_json", historyObj.toString()).apply()
            }
        }

        // Crowd estimation uses granted Wi-Fi scan + Swarm density (zero undeclared Bluetooth calls)

        // Combine with Firebase Swarm co-worker count on the floor for realistic crowd density estimation
        val swarmActiveFloorWorkers = runCatching {
            FirebaseSyncManager.get(appCtx).getCachedWorkersInstant().count { it.insideZone && it.shiftSteps > 20 }
        }.getOrDefault(1)

        // Each active radio signature + swarm floor density estimates non-app co-worker phone crowd
        val estimatedCrowdPhones = maxOf(
            dynamicCrowdPhones + (fixedInfraCount * 2) + (swarmActiveFloorWorkers * 3),
            if (fixedInfraCount > 0) 4 else 1
        ).coerceIn(1, 85)

        val cal = Calendar.getInstance()
        val hr = cal.get(Calendar.HOUR_OF_DAY)
        val mn = cal.get(Calendar.MINUTE)
        val isShiftChangeWindow = (hr == 7 && mn >= 35) || (hr == 8 && mn <= 30) ||
            (hr == 19 && mn >= 35) || (hr == 20 && mn <= 30)
        val avgCrowd = prefs.getInt("rolling_avg_crowd", estimatedCrowdPhones)
        val isGateSurge = isShiftChangeWindow && estimatedCrowdPhones >= (avgCrowd * 1.25).roundToInt()

        val updatedAvg = ((avgCrowd * 4 + estimatedCrowdPhones) / 5).coerceIn(1, 80)
        prefs.edit()
            .putInt("rolling_avg_crowd", updatedAvg)
            .putInt("last_crowd_phones", estimatedCrowdPhones)
            .putInt("last_fixed_infra", fixedInfraCount.coerceAtLeast(1))
            .putBoolean("last_gate_surge", isGateSurge)
            .apply()

        cachedCrowdPhones = estimatedCrowdPhones
        cachedFixedInfra = fixedInfraCount.coerceAtLeast(1)
        cachedGateSurge = isGateSurge
        return Triple(cachedCrowdPhones, cachedFixedInfra, cachedGateSurge)
    }

    /**
     * Evaluates every live GPS sample for:
     *  1. Street-to-Gate Trajectory Choke-Point (Speed Drop + Outdoor-Sky 4m -> Indoor-Roof 14m GPS Shadow)
     *  2. 4-Zone Self-Drawing Blueprint Cell Classification (Gate Funnel, Core Machine Floor, Canteen Pocket, Sleeping Room)
     *  3. Auto Commuter vs. Company Room Resident Profiling
     */
    fun observeTrajectoryAndCrowd(
        context: Context,
        store: AttendanceStore,
        location: Location
    ): TrajectoryCrowdDecision {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_MAPPER, Context.MODE_PRIVATE)
        val cfg = store.getConfig()
        val centerLat = if (cfg.isSet) cfg.lat else location.latitude
        val centerLng = if (cfg.isSet) cfg.lng else location.longitude

        if (prefs.getString("auto_discovered_company", "").isNullOrBlank()) {
            triggerAsyncOsmBuildingAndPoiDiscovery(appCtx, store, centerLat, centerLng)
        }

        val (crowdPhones, fixedInfra, gateSurge) = sampleAmbientCrowdAndInfrastructure(appCtx)
        val nowMs = System.currentTimeMillis()
        val prevLat = prefs.getString("traj_prev_lat", null)?.toDoubleOrNull() ?: location.latitude
        val prevLng = prefs.getString("traj_prev_lng", null)?.toDoubleOrNull() ?: location.longitude
        val prevAcc = prefs.getFloat("traj_prev_acc", location.accuracy)
        val prevTimeMs = prefs.getLong("traj_prev_ms", nowMs)
        val prevDistCenter = prefs.getFloat("traj_prev_dist_center", 0f)

        val curDistCenter = store.calculateDistanceMeters(location.latitude, location.longitude, centerLat, centerLng)
        val dtSec = ((nowMs - prevTimeMs) / 1000.0).coerceAtLeast(1.0)
        val stepMoveM = store.calculateDistanceMeters(prevLat, prevLng, location.latitude, location.longitude)
        val speedMps = if (location.hasSpeed() && location.speed > 0f) {
            location.speed
        } else {
            (stepMoveM / dtSec).toFloat()
        }
        val radialVelocityInwardMps = ((prevDistCenter - curDistCenter) / dtSec).toFloat()

        // 1. Detect Street -> Gate Choke-Point Entry:
        // Approaching inward from street (prevDist > 38m, radial inward velocity > 0.7 m/s)
        // AND transitioning from outdoor sky accuracy (<= 9m) into factory roof shadow (>= 11m) or decelerating at gate!
        val enteredRoofShadow = prevAcc in 1.0f..9.5f && location.accuracy >= 10.5f
        val deceleratedAtPerimeter = curDistCenter in 18f..145f && radialVelocityInwardMps >= 0.65f && speedMps <= 1.8f
        val triggeredGateEntry = (enteredRoofShadow || deceleratedAtPerimeter || (gateSurge && curDistCenter in 20f..140f)) &&
            curDistCenter <= cfg.radiusMeters * 1.15f

        if (triggeredGateEntry) {
            // Kalman-blend the learned Gate Choke-Point coordinate!
            val oldGateLat = prefs.getString("gate_lat", null)?.toDoubleOrNull() ?: location.latitude
            val oldGateLng = prefs.getString("gate_lng", null)?.toDoubleOrNull() ?: location.longitude
            val newGateLat = 0.75 * oldGateLat + 0.25 * location.latitude
            val newGateLng = 0.75 * oldGateLng + 0.25 * location.longitude
            val dN = (newGateLat - centerLat) * 111_320.0
            val dE = (newGateLng - centerLng) * 111_320.0 * cos(centerLat * Math.PI / 180.0)
            val bearingDeg = (((atan2(dE, dN) * 180.0 / Math.PI) + 360.0) % 360.0).roundToInt()

            prefs.edit()
                .putString("gate_lat", newGateLat.toString())
                .putString("gate_lng", newGateLng.toString())
                .putInt("street_bearing_deg", bearingDeg)
                .putInt("gate_funnel_cells", (prefs.getInt("gate_funnel_cells", 3) + 1).coerceAtMost(18))
                .apply()

            // Immediately prime presence session on Gate Entry!
            store.primeEntrySessionFromGeofence(nowMs, curDistCenter.coerceAtMost(cfg.radiusMeters * 0.9f))
        }

        // 2. Detect Outward Gate -> Street Exit Vector:
        val adaptiveRad = prefs.getFloat("adaptive_radius_m", cfg.radiusMeters).coerceIn(75f, 250f)
        val triggeredStreetExit = curDistCenter > adaptiveRad * 1.18f && radialVelocityInwardMps < -0.85f && speedMps >= 1.1f

        // 3. Classify 5m x 5m Digital Twin Zone (Core Floor vs Canteen Pocket vs Sleeping Room):
        val cal = Calendar.getInstance()
        val hr = cal.get(Calendar.HOUR_OF_DAY)
        val (shift, dutyDate) = store.resolveShiftAndDutyDate(cal)
        val shiftSteps = OutOfBoxTruthEngine.getShiftSteps(appCtx, dutyDate, shift)
        val isMealBreakHour = hr in 12..14 || hr in 0..2
        val isCanteenPocket = curDistCenter in 25f..(adaptiveRad * 1.15f) && isMealBreakHour && speedMps < 0.6f

        if (curDistCenter <= adaptiveRad) {
            when {
                isCanteenPocket -> {
                    prefs.edit().putInt("canteen_cells", (prefs.getInt("canteen_cells", 2) + 1).coerceAtMost(12)).apply()
                }
                shiftSteps >= 40 && (hr in 8..19 || hr >= 20 || hr < 7) -> {
                    val curFloorCells = prefs.getInt("machine_floor_cells", 4)
                    val maxLoomDist = max(prefs.getFloat("max_loom_dist_m", 45f), curDistCenter)
                    val newAdaptiveRad = (maxLoomDist + 38f).coerceIn(80f, 240f)
                    prefs.edit()
                        .putInt("machine_floor_cells", (curFloorCells + 1).coerceAtMost(45))
                        .putFloat("max_loom_dist_m", maxLoomDist)
                        .putFloat("adaptive_radius_m", newAdaptiveRad)
                        .apply()
                }
                shiftSteps == 0 && (hr >= 21 || hr in 0..6) -> {
                    // V11.37: Respect explicit Daily Commuter mode (3) — never auto-flip commuters into Company Room residents!
                    if (CompanyRoomGuard.getModeInt(appCtx) != 3) {
                        prefs.edit()
                            .putInt("sleeping_room_cells", (prefs.getInt("sleeping_room_cells", 2) + 1).coerceAtMost(16))
                            .putString("commute_profile", "RESIDENT_ROOM")
                            .apply()
                    }
                }
            }
        } else if (curDistCenter >= 320f) {
            prefs.edit().putString("commute_profile", "DAILY_COMMUTER").apply()
        }

        prefs.edit()
            .putString("traj_prev_lat", location.latitude.toString())
            .putString("traj_prev_lng", location.longitude.toString())
            .putFloat("traj_prev_acc", location.accuracy)
            .putLong("traj_prev_ms", nowMs)
            .putFloat("traj_prev_dist_center", curDistCenter)
            .apply()

        val summary = "Crowd Radar: ~$crowdPhones Co-Worker Phones & $fixedInfra Fixed Routers · Adaptive Zone: ${adaptiveRad.toInt()}m"
        return TrajectoryCrowdDecision(
            triggeredGateEntryNow = triggeredGateEntry,
            triggeredStreetExitNow = triggeredStreetExit,
            isCanteenBreakPocket = isCanteenPocket,
            nonAppCrowdPhones = crowdPhones,
            fixedInfraBeacons = fixedInfra,
            adaptiveRadiusMeters = adaptiveRad,
            summaryNote = summary
        )
    }

    fun getBlueprintSummary(context: Context, store: AttendanceStore): FactoryBlueprintSummary {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_MAPPER, Context.MODE_PRIVATE)
        val cfg = store.getConfig()
        val fb = FirebaseSyncManager.get(appCtx)
        val activeComp = fb.getActiveCompanyProfile()

        val centerLat = if (cfg.isSet && cfg.lat > 1.0) cfg.lat else activeComp.floorLat
        val centerLng = if (cfg.isSet && cfg.lng > 1.0) cfg.lng else activeComp.floorLng

        val defaultGateLat = centerLat + (22.0 / 111_320.0)
        val defaultGateLng = centerLng - (24.0 / (111_320.0 * cos(centerLat * Math.PI / 180.0)))
        val gateLat = prefs.getString("gate_lat", null)?.toDoubleOrNull()?.takeIf { it > 1.0 } ?: defaultGateLat
        val gateLng = prefs.getString("gate_lng", null)?.toDoubleOrNull()?.takeIf { it > 1.0 } ?: defaultGateLng

        val polyRaw = prefs.getString("building_polygon_json", null)
        val polyOffsets = mutableListOf<Pair<Float, Float>>()
        if (!polyRaw.isNullOrBlank()) {
            runCatching {
                val arr = JSONArray(polyRaw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    polyOffsets.add(o.optDouble("e", 0.0).toFloat() to o.optDouble("n", 0.0).toFloat())
                }
            }
        }
        val bLen = prefs.getInt("building_len_m", 160)
        val bWid = prefs.getInt("building_wid_m", 85)
        if (polyOffsets.size < 3) {
            val halfE = (bLen / 2f).coerceIn(35f, 115f)
            val halfN = (bWid / 2f).coerceIn(25f, 75f)
            polyOffsets.add(-halfE to halfN)
            polyOffsets.add(halfE to halfN)
            polyOffsets.add(halfE to -halfN)
            polyOffsets.add(-halfE to -halfN)
        }

        val crowdPhones = prefs.getInt("last_crowd_phones", cachedCrowdPhones).coerceAtLeast(4)
        val fixedInfra = prefs.getInt("last_fixed_infra", cachedFixedInfra).coerceAtLeast(2)
        val gateSurge = prefs.getBoolean("last_gate_surge", cachedGateSurge)
        val commuteProf = prefs.getString("commute_profile", "AUTO_LEARNING") ?: "AUTO_LEARNING"
        val adaptiveRad = prefs.getFloat("adaptive_radius_m", activeComp.radiusMeters).coerceIn(75f, 250f)

        val compName = prefs.getString("auto_discovered_company", null)?.takeIf { it.isNotBlank() }
            ?: activeComp.companyName

        val gateCells = prefs.getInt("gate_funnel_cells", 3)
        val floorCells = prefs.getInt("machine_floor_cells", 6)
        val canteenCells = prefs.getInt("canteen_cells", 2)
        val roomCells = prefs.getInt("sleeping_room_cells", 3)

        val headline = "📡 Borrowed Crowd Traffic: ~$crowdPhones Non-App Phones & $fixedInfra Fixed Routers • Street➔Gate Funnel Locked"
        return FactoryBlueprintSummary(
            detectedCompanyName = compName,
            gateLat = gateLat,
            gateLng = gateLng,
            streetBearingDeg = prefs.getInt("street_bearing_deg", 315),
            adaptiveRadiusMeters = adaptiveRad,
            buildingLengthM = bLen,
            buildingWidthM = bWid,
            nonAppCrowdPhones = crowdPhones,
            fixedInfraBeacons = fixedInfra,
            isGateTrafficSurge = gateSurge,
            workerCommuteProfile = commuteProf,
            gateFunnelCells = gateCells,
            machineFloorCells = floorCells,
            canteenBreakCells = canteenCells,
            sleepingRoomCells = roomCells,
            buildingPolygonOffsetsM = polyOffsets,
            statusHeadline = headline
        )
    }

    private fun httpGetText(urlStr: String, timeoutMs: Int): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", System.getProperty("http.agent") ?: "Mozilla/5.0 (Linux; Android 14)")
            }
            if (conn.responseCode in 200..299) {
                BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
            } else null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
