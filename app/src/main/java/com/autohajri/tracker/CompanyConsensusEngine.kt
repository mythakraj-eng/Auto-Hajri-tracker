package com.autohajri.tracker

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.tasks.Tasks
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong

data class CompanyVerificationResult(
    val companyName: String,
    val confirmed: Boolean,
    val mapVerified: Boolean,
    val mapSource: String,
    val mapMatchedPlace: String,
    val sensorScore: Int,
    val workFloorConfirmed: Boolean,
    val updatedWorkersCount: Int,
    val clusterKey: String,
    val reason: String
)

/**
 * Modular Company Consensus & Location Verification Engine:
 * 1. Classifies worker environment via 10-Sensor Habit AI (WorkEnvironmentClassifier) + Wi-Fi BSSID + GPS.
 * 2. Verifies entered company name against Google Maps Geocoder and OSM Nominatim reverse-geocoding.
 * 3. Runs cluster consensus in Firebase RTDB and automatically updates all same-company worker phones.
 */
object CompanyConsensusEngine {

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private const val CLUSTER_RADIUS_METERS = 280f
    private const val CONFIRM_WEIGHT_THRESHOLD = 4
    private const val PREFS_SYNC_GUARD = "auto_hajri_company_consensus_v1"

    private val GENERIC_STOPWORDS = setOf(
        "pvt", "ltd", "limited", "private", "llp", "inc", "co", "company",
        "plant", "unit", "factory", "industries", "industry", "industrial",
        "enterprises", "enterprise", "works", "india", "auto", "hajri", "the", "and"
    )

    fun submitAndVerifyCompanyAsync(
        context: Context,
        enteredCompany: String,
        onComplete: ((CompanyVerificationResult) -> Unit)? = null
    ) {
        val appContext = context.applicationContext
        val cleanCompany = enteredCompany.trim()
        if (cleanCompany.isBlank() || cleanCompany.equals("Auto Hajri Plant", ignoreCase = true)) {
            return
        }

        executor.execute {
            val result = runCatching {
                executeVerificationAndPropagation(appContext, cleanCompany)
            }.getOrElse { err ->
                CompanyVerificationResult(
                    companyName = cleanCompany,
                    confirmed = false,
                    mapVerified = false,
                    mapSource = "None",
                    mapMatchedPlace = "",
                    sensorScore = 0,
                    workFloorConfirmed = false,
                    updatedWorkersCount = 0,
                    clusterKey = "",
                    reason = "Verification deferred: ${err.message ?: "offline"}"
                )
            }
            if (onComplete != null) {
                mainHandler.post { onComplete(result) }
            }
        }
    }

    fun syncConfirmedCompanyForThisDevice(context: Context, force: Boolean = false) {
        val appContext = context.applicationContext
        val guardPrefs = appContext.getSharedPreferences(PREFS_SYNC_GUARD, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!force && now - guardPrefs.getLong("last_pull_ms", 0L) < 2 * 60 * 1000L) {
            return
        }
        guardPrefs.edit().putLong("last_pull_ms", now).apply()

        executor.execute {
            runCatching {
                val fb = FirebaseSyncManager.get(appContext)
                val devId = fb.deviceId()
                val localProf = fb.getLocalProfile()

                // 1. Check direct confirmed flag on this worker's Firebase profile
                val (wCode, wRaw) = httpRequest("GET", "${FirebaseSyncManager.RTDB_BASE_URL}/workers/$devId/profile.json", null)
                if (wCode in 200..299 && !wRaw.isNullOrBlank() && wRaw != "null") {
                    val pObj = JSONObject(wRaw)
                    val remoteCompany = pObj.optString("companyName", "").trim()
                    val remoteConfirmed = pObj.optBoolean("companyConfirmed", false)
                    val clusterKey = pObj.optString("companyClusterKey", "")
                    if (remoteConfirmed && remoteCompany.isNotBlank() &&
                        !remoteCompany.equals("Auto Hajri Plant", ignoreCase = true) &&
                        !remoteCompany.equals(localProf.companyName, ignoreCase = false)
                    ) {
                        fb.applyConfirmedCompanyFromConsensus(remoteCompany, clusterKey)
                        return@runCatching
                    }
                }

                // 2. Check geo/wifi cluster confirmed company
                val store = AttendanceStore(appContext)
                val (lat, lng) = resolveBestCoordinates(appContext, store)
                val bssid = WifiAnchorHelper.currentConnectedBssid(appContext)
                val clusterKey = buildClusterKey(lat, lng, bssid) ?: return@runCatching

                val (cCode, cRaw) = httpRequest(
                    "GET",
                    "${FirebaseSyncManager.RTDB_BASE_URL}/company_clusters/$clusterKey/confirmed.json",
                    null
                )
                if (cCode in 200..299 && !cRaw.isNullOrBlank() && cRaw != "null") {
                    val cObj = JSONObject(cRaw)
                    val confirmedCompany = cObj.optString("companyName", "").trim()
                    if (confirmedCompany.isNotBlank() &&
                        !confirmedCompany.equals("Auto Hajri Plant", ignoreCase = true) &&
                        !confirmedCompany.equals(localProf.companyName, ignoreCase = false)
                    ) {
                        fb.applyConfirmedCompanyFromConsensus(confirmedCompany, clusterKey)
                    }
                }
            }
        }
    }

    private fun executeVerificationAndPropagation(
        appContext: Context,
        cleanCompany: String
    ): CompanyVerificationResult {
        val store = AttendanceStore(appContext)
        val fb = FirebaseSyncManager.get(appContext)
        val devId = fb.deviceId()

        val (lat, lng, locObj) = resolveBestLocationWithObject(appContext, store)
        val bssid = WifiAnchorHelper.currentConnectedBssid(appContext)
        val clusterKey = buildClusterKey(lat, lng, bssid) ?: "global_unpinned"

        // 1. Classify by 10-Sensor Habit AI + GPS Duty Zone + Wi-Fi BSSID
        val audit = WorkEnvironmentClassifier.analyzeEnvironment(appContext, store, locObj)
        val cfg = store.getConfig()
        val insideZone = if (cfg.isSet && lat != 0.0 && lng != 0.0) {
            store.calculateDistanceMeters(cfg.lat, cfg.lng, lat, lng) <= maxOf(cfg.radiusMeters, 150f)
        } else {
            store.getLastRadarSummary().second
        }

        var sensorWeight = 1
        if (audit.isWorkFloorConfirmed || audit.score >= WorkEnvironmentClassifier.PASS_THRESHOLD) {
            sensorWeight += 3
        }
        if (insideZone) sensorWeight += 2
        if (bssid != null) sensorWeight += 2
        if (BuildConfig.IS_MASTER_APP) sensorWeight += 5

        // 2. Verify against Google Maps Geocoder & OSM Nominatim
        val mapCheck = verifyCompanyWithLocationSystems(appContext, cleanCompany, lat, lng)
        val totalSubmissionWeight = sensorWeight + mapCheck.bonusWeight

        // 3. Record proposal in Firebase cluster
        val proposalKey = normalizeKey(cleanCompany)
        val proposalUrl = "${FirebaseSyncManager.RTDB_BASE_URL}/company_clusters/$clusterKey/proposals/$proposalKey.json"
        val (_, existingRaw) = httpRequest("GET", proposalUrl, null)
        val existingObj = if (!existingRaw.isNullOrBlank() && existingRaw != "null") {
            runCatching { JSONObject(existingRaw) }.getOrElse { JSONObject() }
        } else {
            JSONObject()
        }

        val votersObj = existingObj.optJSONObject("voters") ?: JSONObject()
        votersObj.put(devId, totalSubmissionWeight)

        var aggregateWeight = 0
        val voterKeys = votersObj.keys()
        while (voterKeys.hasNext()) {
            aggregateWeight += votersObj.optInt(voterKeys.next(), 0)
        }

        val proposalPayload = JSONObject().apply {
            put("companyName", cleanCompany)
            put("normalizedKey", proposalKey)
            put("lat", lat)
            put("lng", lng)
            put("bssid", bssid ?: "")
            put("sensorScore", audit.score)
            put("workFloorConfirmed", audit.isWorkFloorConfirmed)
            put("mapVerified", mapCheck.verified)
            put("mapSource", mapCheck.source)
            put("mapMatchedPlace", mapCheck.matchedPlace)
            put("totalWeight", aggregateWeight)
            put("voters", votersObj)
            put("updatedAt", System.currentTimeMillis())
        }
        httpRequest("PUT", proposalUrl, proposalPayload.toString())

        // 4. Confirmation decision
        val isConfirmed = BuildConfig.IS_MASTER_APP ||
            (mapCheck.verified && (audit.isWorkFloorConfirmed || insideZone || audit.score >= WorkEnvironmentClassifier.PASS_THRESHOLD)) ||
            aggregateWeight >= CONFIRM_WEIGHT_THRESHOLD

        var updatedCount = 0
        if (isConfirmed) {
            val confirmedPayload = JSONObject().apply {
                put("companyName", cleanCompany)
                put("normalizedKey", proposalKey)
                put("lat", lat)
                put("lng", lng)
                put("bssid", bssid ?: "")
                put("sensorScore", audit.score)
                put("workFloorConfirmed", audit.isWorkFloorConfirmed)
                put("mapVerified", mapCheck.verified)
                put("mapSource", mapCheck.source)
                put("mapMatchedPlace", mapCheck.matchedPlace)
                put("totalWeight", aggregateWeight)
                put("confirmedBy", devId)
                put("confirmedAt", System.currentTimeMillis())
            }
            httpRequest(
                "PUT",
                "${FirebaseSyncManager.RTDB_BASE_URL}/company_clusters/$clusterKey/confirmed.json",
                confirmedPayload.toString()
            )

            fb.applyConfirmedCompanyFromConsensus(cleanCompany, clusterKey)
            updatedCount = propagateCompanyToSameCompanyWorkers(
                store = store,
                selfDeviceId = devId,
                confirmedCompany = cleanCompany,
                clusterKey = clusterKey,
                lat = lat,
                lng = lng,
                bssid = bssid
            )
        }

        val reason = buildString {
            if (isConfirmed) append("Confirmed") else append("Pending consensus")
            if (mapCheck.verified) append(" • ${mapCheck.source}: ${mapCheck.matchedPlace}")
            append(" • Sensor AI ${audit.score}/100")
            if (updatedCount > 0) append(" • Updated $updatedCount worker(s)")
        }

        return CompanyVerificationResult(
            companyName = cleanCompany,
            confirmed = isConfirmed,
            mapVerified = mapCheck.verified,
            mapSource = mapCheck.source,
            mapMatchedPlace = mapCheck.matchedPlace,
            sensorScore = audit.score,
            workFloorConfirmed = audit.isWorkFloorConfirmed,
            updatedWorkersCount = updatedCount,
            clusterKey = clusterKey,
            reason = reason
        )
    }

    private fun propagateCompanyToSameCompanyWorkers(
        store: AttendanceStore,
        selfDeviceId: String,
        confirmedCompany: String,
        clusterKey: String,
        lat: Double,
        lng: Double,
        bssid: String?
    ): Int {
        var updatedCount = 0
        val (code, raw) = httpRequest("GET", "${FirebaseSyncManager.RTDB_BASE_URL}/workers.json", null)
        if (code !in 200..299 || raw.isNullOrBlank() || raw == "null") return 0

        val root = JSONObject(raw)
        val keys = root.keys()
        val now = System.currentTimeMillis()

        while (keys.hasNext()) {
            val wKey = keys.next()
            val node = root.optJSONObject(wKey) ?: continue
            val prof = node.optJSONObject("profile") ?: continue

            val wLat = prof.optDouble("dutyLat", 0.0)
            val wLng = prof.optDouble("dutyLng", 0.0)
            val wBssid = prof.optString("wifiBssid", "").trim()
            val wCluster = prof.optString("companyClusterKey", "").trim()
            val existingCompany = prof.optString("companyName", "").trim()

            val sameGeoCluster = lat != 0.0 && lng != 0.0 && wLat != 0.0 && wLng != 0.0 &&
                store.calculateDistanceMeters(lat, lng, wLat, wLng) <= CLUSTER_RADIUS_METERS
            val sameWifi = !bssid.isNullOrBlank() && wBssid.equals(bssid, ignoreCase = true)
            val sameClusterTag = wCluster.isNotBlank() && wCluster == clusterKey

            if (sameGeoCluster || sameWifi || sameClusterTag || wKey == selfDeviceId) {
                if (!existingCompany.equals(confirmedCompany, ignoreCase = false) ||
                    !prof.optBoolean("companyConfirmed", false)
                ) {
                    val patch = JSONObject().apply {
                        put("companyName", confirmedCompany)
                        put("companyConfirmed", true)
                        put("companyClusterKey", clusterKey)
                        put("companyConfirmedAt", now)
                    }
                    val (pCode, _) = httpRequest(
                        "PATCH",
                        "${FirebaseSyncManager.RTDB_BASE_URL}/workers/$wKey/profile.json",
                        patch.toString()
                    )
                    if (pCode in 200..299 && wKey != selfDeviceId) {
                        updatedCount++
                    }
                }
            }
        }
        return updatedCount
    }

    private data class MapMatchResult(
        val verified: Boolean,
        val source: String,
        val matchedPlace: String,
        val bonusWeight: Int
    )

    private fun verifyCompanyWithLocationSystems(
        context: Context,
        companyName: String,
        lat: Double,
        lng: Double
    ): MapMatchResult {
        if (lat == 0.0 && lng == 0.0) {
            return MapMatchResult(false, "None", "", 0)
        }
        val tokens = extractMeaningfulTokens(companyName)
        if (tokens.isEmpty()) {
            return MapMatchResult(false, "None", "", 0)
        }

        // 1. Google Maps / Android Geocoder
        runCatching {
            @Suppress("DEPRECATION")
            val addresses = Geocoder(context, Locale.getDefault()).getFromLocation(lat, lng, 3)
            if (!addresses.isNullOrEmpty()) {
                for (addr in addresses) {
                    val specificCandidates = listOfNotNull(
                        addr.featureName,
                        addr.premises,
                        addr.thoroughfare,
                        addr.subLocality,
                        addr.getAddressLine(0)
                    )
                    for (cand in specificCandidates) {
                        if (matchesCompanyTokens(cand, tokens)) {
                            return MapMatchResult(
                                verified = true,
                                source = "Google Maps Geocoder",
                                matchedPlace = cand.take(60),
                                bonusWeight = 4
                            )
                        }
                    }
                }
            }
        }

        // 2. Fallback: OpenStreetMap Nominatim Reverse Geocoding
        runCatching {
            val latStr = URLEncoder.encode(String.format(Locale.US, "%.6f", lat), "UTF-8")
            val lngStr = URLEncoder.encode(String.format(Locale.US, "%.6f", lng), "UTF-8")
            val url = "https://nominatim.openstreetmap.org/reverse?format=jsonv2&lat=$latStr&lon=$lngStr&zoom=18&addressdetails=1"
            val (code, raw) = httpGetNominatim(url)
            if (code in 200..299 && !raw.isNullOrBlank()) {
                val obj = JSONObject(raw)
                val addrObj = obj.optJSONObject("address") ?: JSONObject()
                val candidates = listOf(
                    obj.optString("name", ""),
                    addrObj.optString("industrial", ""),
                    addrObj.optString("commercial", ""),
                    addrObj.optString("building", ""),
                    addrObj.optString("company", ""),
                    addrObj.optString("road", ""),
                    addrObj.optString("suburb", ""),
                    obj.optString("display_name", "")
                ).filter { it.isNotBlank() }

                for (cand in candidates) {
                    if (matchesCompanyTokens(cand, tokens)) {
                        return MapMatchResult(
                            verified = true,
                            source = "OSM Nominatim",
                            matchedPlace = cand.take(60),
                            bonusWeight = 4
                        )
                    }
                }
            }
        }

        return MapMatchResult(false, "None", "", 0)
    }

    private fun extractMeaningfulTokens(raw: String): List<String> {
        return raw.lowercase(Locale.US)
            .split(Regex("[^a-z0-9]+"))
            .map { it.trim() }
            .filter { it.length >= 3 && it !in GENERIC_STOPWORDS }
    }

    private fun matchesCompanyTokens(candidate: String, companyTokens: List<String>): Boolean {
        val candTokens = extractMeaningfulTokens(candidate).toSet()
        if (candTokens.isEmpty()) return false
        val overlap = companyTokens.count { tok ->
            candTokens.any { c -> c == tok || (tok.length >= 4 && (c.contains(tok) || tok.contains(c))) }
        }
        return overlap >= 1
    }

    private fun normalizeKey(companyName: String): String {
        val clean = companyName.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "_").trim('_')
        return clean.ifBlank { "default_company" }.take(48)
    }

    private fun buildClusterKey(lat: Double, lng: Double, bssid: String?): String? {
        if (lat != 0.0 && lng != 0.0) {
            val latBucket = (lat * 500.0).roundToLong()
            val lngBucket = (lng * 500.0).roundToLong()
            return "geo_${latBucket}_${lngBucket}"
        }
        if (!bssid.isNullOrBlank()) {
            return "wifi_${bssid.replace(":", "").lowercase(Locale.US)}"
        }
        return null
    }

    private fun resolveBestCoordinates(context: Context, store: AttendanceStore): Pair<Double, Double> {
        val (lat, lng, _) = resolveBestLocationWithObject(context, store)
        return lat to lng
    }

    private fun resolveBestLocationWithObject(
        context: Context,
        store: AttendanceStore
    ): Triple<Double, Double, Location?> {
        val cfg = store.getConfig()
        val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

        var liveLoc: Location? = null
        if (hasPerm) {
            liveLoc = runCatching {
                Tasks.await(
                    LocationServices.getFusedLocationProviderClient(context).lastLocation,
                    2000,
                    TimeUnit.MILLISECONDS
                )
            }.getOrNull()

            if (liveLoc == null) {
                val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                liveLoc = runCatching {
                    lm?.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                        ?: lm?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                }.getOrNull()
            }
        }

        return when {
            cfg.isSet && cfg.lat != 0.0 && cfg.lng != 0.0 -> Triple(cfg.lat, cfg.lng, liveLoc)
            liveLoc != null -> Triple(liveLoc.latitude, liveLoc.longitude, liveLoc)
            else -> Triple(0.0, 0.0, null)
        }
    }

    private fun httpGetNominatim(urlStr: String): Pair<Int, String?> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4500
                readTimeout = 4500
                setRequestProperty("User-Agent", "AutoHajriPro/10.1 (android)")
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.let { BufferedReader(InputStreamReader(it)).readText() }
            code to body
        } catch (_: Exception) {
            -1 to null
        } finally {
            conn?.disconnect()
        }
    }

    private fun httpRequest(method: String, urlStr: String, jsonBody: String?): Pair<Int, String?> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = if (method == "PATCH") "POST" else method
                if (method == "PATCH") {
                    setRequestProperty("X-HTTP-Method-Override", "PATCH")
                }
                connectTimeout = 7000
                readTimeout = 7000
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                if (jsonBody != null) {
                    doOutput = true
                    OutputStreamWriter(outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.let { BufferedReader(InputStreamReader(it)).readText() }
            code to body
        } catch (_: Exception) {
            -1 to null
        } finally {
            conn?.disconnect()
        }
    }
}
