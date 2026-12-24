package com.autohajri.tracker

import android.annotation.SuppressLint
import android.content.Context
import android.location.Geocoder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

data class WorkerProfileInfo(
    val deviceId: String,
    val name: String,
    val phone: String,
    val companyName: String,
    val role: String,
    val deviceModel: String,
    val isRegistered: Boolean
)

data class CompanyEnterpriseProfile(
    val companySlug: String,
    val companyName: String,
    val branchUnit: String,
    val lat: Double,
    val lng: Double,
    val floorLat: Double,
    val floorLng: Double,
    val radiusMeters: Float,
    val dwellMinutes: Int,
    val weekOffDay: Int,
    val workerCount: Int,
    val presentCount: Int,
    val workingCount: Int
)

data class FirebaseWorkerNode(
    val deviceId: String,
    val name: String,
    val phone: String,
    val companyName: String,
    val role: String,
    val deviceModel: String,
    val appVersion: String,
    val lastActiveDate: String,
    val lastSeenTime: String,
    val todayStatus: String,
    val todayBadge: String,
    val inTime: String,
    val nightTime: String,
    val lastLat: Double,
    val lastLng: Double,
    val dutyLat: Double,
    val dutyLng: Double,
    val hasRealLiveGps: Boolean,
    val isSeedEchoZeroSteps: Boolean = false,
    val hasLockedRoomPin: Boolean = false,
    val aiLearnedZoneOverride: String = "",
    val dutyRadiusMeters: Float,
    val remoteRefApplied: Boolean,
    val roomMode: Int,
    val dwellMinutes: Int,
    val weekOffDay: Int,
    val workerSettingsLockedByMaster: Boolean,
    val shiftSteps: Int,
    val distanceMeters: Float,
    val insideZone: Boolean,
    val isResident: Boolean,
    val aiScore: Int,
    val aiMode: String,
    val rlDriftMeters: Float,
    val rlConfidencePct: Int,
    val rlWorkVoxels: Int,
    val totalUnits: Int,
    val doubleCount: Int,
    val shiftChangeCount: Int,
    val absentCount: Int,
    val recordsMap: Map<String, HajriRecord>,
    val permFineLoc: Boolean = true,
    val permBgLoc: Boolean = true,
    val gpsOn: Boolean = true,
    val batteryUnrestricted: Boolean = true,
    val batterySaverOn: Boolean = false,
    val clockOk: Boolean = true,
    val notifAllowed: Boolean = true,
    val hasHealthTelemetry: Boolean = false,
    val healthSummary: String = "Healthy",
    val employmentStatus: String = "ACTIVE",
    val leftAtMs: Long = 0L,
    val leftReason: String = "",
    val archivedCompany: String = "",
    val switchSignalType: String = "",
    val switchTargetCompany: String = "",
    val switchSignalLat: Double = 0.0,
    val switchSignalLng: Double = 0.0,
    val switchSignalDistKm: Float = 0f,
    val switchSignalDays: Int = 0,
    val companyHistoryJson: String = "",
    val lastUpdatedMs: Long = 0L
)

class FirebaseSyncManager private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val offlineQueue by lazy { OfflineSyncQueue(appContext) }
    private val prefs = appContext.getSharedPreferences(PREFS_PROFILE, Context.MODE_PRIVATE)
    // Separate fast 4-thread pool for user edits/fetches vs single-thread background telemetry
    private val fastExecutor = Executors.newFixedThreadPool(4)
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val cachedWorkersMap = ConcurrentHashMap<String, FirebaseWorkerNode>()
    private val cachedCompaniesMap = ConcurrentHashMap<String, CompanyEnterpriseProfile>()
    private val uiListeners = CopyOnWriteArraySet<() -> Unit>()
    @Volatile private var lastPayloadSignature: String = ""
    @Volatile private var realtimeLoopActive: Boolean = false

    private val realtimePollRunnable = object : Runnable {
        override fun run() {
            if (!realtimeLoopActive) return
            if (BuildConfig.IS_MASTER_APP) {
                fetchAllWorkersFromFirebase(forceNetwork = true) { _ ->
                    // Master-only fleet poll
                }
            } else {
                fastExecutor.execute {
                    val changed = pullAndApplyMasterRemoteReferenceAndRules()
                    if (changed) {
                        runCatching { pushProfileSummaryNow() }
                        runCatching { AutoHajriForegroundService.syncLiveNotification(appContext) }
                        mainHandler.post { notifyAllInterfacesChanged() }
                    }
                }
            }
            if (realtimeLoopActive) {
                mainHandler.postDelayed(this, 15000L)
            }
        }
    }

    init {
        val cachedCompaniesRaw = prefs.getString("cached_companies_raw_json", null)
        if (!cachedCompaniesRaw.isNullOrBlank() && cachedCompaniesRaw != "null") {
            runCatching { parseCompaniesJsonToMap(cachedCompaniesRaw) }
        }
        val cachedRaw = prefs.getString("cached_workers_raw_json", null)
        if (!cachedRaw.isNullOrBlank() && cachedRaw != "null") {
            runCatching {
                val parsed = parseWorkersJsonToNodes(cachedRaw, performAutoHealWrites = false)
                for (w in parsed) {
                    cachedWorkersMap[w.deviceId] = w
                }
            }
        }
    }

    fun isConfigured(): Boolean = true

    fun resolveActiveDutyDateStr(): String {
        return ShiftPolicy.resolve(Calendar.getInstance()).second
    }

    fun onLocalDutyConfigUpdated(
        lat: Double,
        lng: Double,
        radiusMeters: Float,
        dwellMinutes: Int,
        weekOffDay: Int
    ) {
        val myId = deviceId()
        cachedWorkersMap[myId]?.let { cur ->
            cachedWorkersMap[myId] = cur.copy(
                lastLat = if (lat != 0.0) lat else cur.lastLat,
                lastLng = if (lng != 0.0) lng else cur.lastLng,
                dutyLat = if (lat != 0.0) lat else cur.dutyLat,
                dutyLng = if (lng != 0.0) lng else cur.dutyLng,
                dutyRadiusMeters = radiusMeters,
                dwellMinutes = dwellMinutes,
                weekOffDay = weekOffDay
            )
        }
        if (BuildConfig.IS_MASTER_APP && lat != 0.0 && lng != 0.0) {
            val activeComp = getActiveCompanyProfile()
            saveOrUpdateCompanyInRegistry(
                companyName = activeComp.companyName,
                branchUnit = activeComp.branchUnit,
                lat = lat,
                lng = lng,
                radiusMeters = radiusMeters,
                dwellMinutes = dwellMinutes,
                weekOffDay = weekOffDay,
                setAsActiveFilter = false
            )
        } else {
            notifyAllInterfacesChanged()
        }
        syncAllLocalRecords()
    }


    fun registerUiSyncListener(listener: () -> Unit) {
        uiListeners.add(listener)
    }

    fun unregisterUiSyncListener(listener: () -> Unit) {
        uiListeners.remove(listener)
    }

    fun notifyAllInterfacesChanged() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            for (l in uiListeners) runCatching { l.invoke() }
        } else {
            mainHandler.post {
                for (l in uiListeners) runCatching { l.invoke() }
            }
        }
    }

    fun normalizeCompanySlug(rawName: String): String {
        val clean = rawName.trim().lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
        return clean.ifBlank { "saboo_silk_mills" }
    }

    fun formatCompanyDisplayName(rawName: String): String {
        val trimmed = rawName.trim().ifBlank { "Saboo Silk Mills" }
        return trimmed.split(Regex("\\s+")).joinToString(" ") { word ->
            word.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
        }
    }

    fun getActiveCompanyFilterSlug(): String {
        return prefs.getString("master_active_company_slug", "__ALL__") ?: "__ALL__"
    }

    fun setActiveCompanyFilterSlug(slugOrAll: String) {
        prefs.edit().putString("master_active_company_slug", slugOrAll).apply()
        notifyAllInterfacesChanged()
    }

    fun isHideMasterAndGhostDevicesEnabled(): Boolean {
        return prefs.getBoolean("hide_master_and_ghost_devices", true)
    }

    fun setHideMasterAndGhostDevicesEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("hide_master_and_ghost_devices", enabled).apply()
        notifyAllInterfacesChanged()
    }

    fun getArchivedWorkersInstant(applyCompanyFilter: Boolean = true): List<FirebaseWorkerNode> {
        val activeSlug = getActiveCompanyFilterSlug()
        return cachedWorkersMap.values
            .filter { w ->
                w.employmentStatus == "LEFT_COMPANY" &&
                    (!applyCompanyFilter || activeSlug == "__ALL__" || normalizeCompanySlug(w.companyName) == activeSlug)
            }
            .sortedByDescending { it.leftAtMs }
    }

    fun getCachedWorkersInstant(applyCompanyFilter: Boolean = true, includeLeft: Boolean = false): List<FirebaseWorkerNode> {
        val hideGhost = isHideMasterAndGhostDevicesEnabled()
        val myDevId = deviceId()
        val activeSlug = getActiveCompanyFilterSlug()

        return cachedWorkersMap.values
            .filter { w ->
                if (!includeLeft && w.employmentStatus == "LEFT_COMPANY") {
                    return@filter false
                }
                if (hideGhost) {
                    if (BuildConfig.IS_MASTER_APP && w.deviceId == myDevId && cachedWorkersMap.size > 1) {
                        return@filter false
                    }
                    val isUnregisteredMasterModel = w.name.contains("motorola edge 50 fusion", ignoreCase = true) &&
                        w.totalUnits == 0 && w.todayStatus == "WAITING" && w.distanceMeters > 400f
                    if (isUnregisteredMasterModel && cachedWorkersMap.size > 1) {
                        return@filter false
                    }
                }
                if (applyCompanyFilter && activeSlug != "__ALL__") {
                    normalizeCompanySlug(w.companyName) == activeSlug
                } else {
                    true
                }
            }
            .sortedWith(
                compareByDescending<FirebaseWorkerNode> { it.insideZone }
                    .thenByDescending { it.totalUnits }
                    .thenBy { it.distanceMeters }
            )
    }

    fun getAllCompaniesInstant(): List<CompanyEnterpriseProfile> {
        val allWorkers = getCachedWorkersInstant(applyCompanyFilter = false)
        val bySlug = linkedMapOf<String, MutableList<FirebaseWorkerNode>>()
        for (w in allWorkers) {
            val slug = normalizeCompanySlug(w.companyName)
            bySlug.getOrPut(slug) { mutableListOf() }.add(w)
        }

        val allSlugs = linkedSetOf<String>()
        allSlugs.addAll(cachedCompaniesMap.keys)
        allSlugs.addAll(bySlug.keys)
        if (allSlugs.isEmpty()) {
            allSlugs.add("saboo_silk_mills")
        }

        val result = mutableListOf<CompanyEnterpriseProfile>()
        for (slug in allSlugs) {
            val meta = cachedCompaniesMap[slug]
            val wkList = bySlug[slug].orEmpty()
            val firstWk = wkList.firstOrNull()
            val displayName = meta?.companyName?.takeIf { it.isNotBlank() }
                ?: formatCompanyDisplayName(firstWk?.companyName ?: slug.replace('_', ' '))
            val branch = meta?.branchUnit?.takeIf { it.isNotBlank() } ?: "Verified Industrial Unit"

            val inZoneWorkers = wkList.filter { it.insideZone && it.dutyLat > 1.0 && it.dutyLng > 1.0 }
            val fallbackLat = inZoneWorkers.map { it.dutyLat }.average().takeIf { !it.isNaN() && it > 1.0 }
                ?: firstWk?.dutyLat?.takeIf { it > 1.0 } ?: 21.397224
            val fallbackLng = inZoneWorkers.map { it.dutyLng }.average().takeIf { !it.isNaN() && it > 1.0 }
                ?: firstWk?.dutyLng?.takeIf { it > 1.0 } ?: 72.937668

            val cLat = meta?.lat?.takeIf { it > 1.0 } ?: fallbackLat
            val cLng = meta?.lng?.takeIf { it > 1.0 } ?: fallbackLng
            val fLat = meta?.floorLat?.takeIf { it > 1.0 } ?: cLat
            val fLng = meta?.floorLng?.takeIf { it > 1.0 } ?: cLng
            val rad = meta?.radiusMeters?.takeIf { it >= 50f } ?: (firstWk?.dutyRadiusMeters ?: 150f)
            val dwell = meta?.dwellMinutes?.takeIf { it >= 5 } ?: (firstWk?.dwellMinutes ?: 15)
            val weekOff = meta?.weekOffDay ?: 0

            val presentCnt = wkList.count {
                it.todayStatus == "PRESENT" || it.todayStatus == "DOUBLE" ||
                    it.todayStatus == "SHIFT_CHANGE" || it.todayStatus == "WORKING" ||
                    it.todayStatus == "WORKING_DOUBLE"
            }
            val workingCnt = wkList.count {
                it.todayStatus == "WORKING" || it.todayStatus == "WORKING_DOUBLE"
            }

            result.add(
                CompanyEnterpriseProfile(
                    companySlug = slug,
                    companyName = displayName,
                    branchUnit = branch,
                    lat = cLat,
                    lng = cLng,
                    floorLat = fLat,
                    floorLng = fLng,
                    radiusMeters = rad,
                    dwellMinutes = dwell,
                    weekOffDay = weekOff,
                    workerCount = wkList.size,
                    presentCount = presentCnt,
                    workingCount = workingCnt
                )
            )
        }
        return result.sortedWith(
            compareByDescending<CompanyEnterpriseProfile> { it.workerCount }
                .thenBy { it.companyName.lowercase(Locale.US) }
        )
    }

    fun getActiveCompanyProfile(): CompanyEnterpriseProfile {
        val all = getAllCompaniesInstant()
        val slug = getActiveCompanyFilterSlug()
        if (slug != "__ALL__") {
            all.find { it.companySlug == slug }?.let { return it }
        }
        val localCompanySlug = normalizeCompanySlug(getLocalProfile().companyName)
        return all.find { it.companySlug == localCompanySlug } ?: all.first()
    }

    fun saveOrUpdateCompanyInRegistry(
        companyName: String,
        branchUnit: String,
        lat: Double,
        lng: Double,
        radiusMeters: Float = 150f,
        dwellMinutes: Int = 15,
        weekOffDay: Int = 0,
        setAsActiveFilter: Boolean = true,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        val display = formatCompanyDisplayName(companyName)
        val slug = normalizeCompanySlug(display)
        val existing = cachedCompaniesMap[slug]
        val updated = CompanyEnterpriseProfile(
            companySlug = slug,
            companyName = display,
            branchUnit = branchUnit.trim().ifBlank { existing?.branchUnit ?: "Main Factory Unit" },
            lat = if (lat != 0.0) lat else (existing?.lat ?: 21.397224),
            lng = if (lng != 0.0) lng else (existing?.lng ?: 72.937668),
            floorLat = if (lat != 0.0) lat else (existing?.floorLat ?: 21.39701),
            floorLng = if (lng != 0.0) lng else (existing?.floorLng ?: 72.93793),
            radiusMeters = radiusMeters.coerceIn(60f, 500f),
            dwellMinutes = dwellMinutes.coerceIn(5, 60),
            weekOffDay = weekOffDay,
            workerCount = existing?.workerCount ?: 0,
            presentCount = existing?.presentCount ?: 0,
            workingCount = existing?.workingCount ?: 0
        )
        cachedCompaniesMap[slug] = updated
        if (setAsActiveFilter) {
            prefs.edit().putString("master_active_company_slug", slug).apply()
        }
        notifyAllInterfacesChanged()

        fastExecutor.execute {
            val payload = JSONObject().apply {
                put("companySlug", slug)
                put("companyName", updated.companyName)
                put("branchUnit", updated.branchUnit)
                put("lat", updated.lat)
                put("lng", updated.lng)
                put("floorLat", updated.floorLat)
                put("floorLng", updated.floorLng)
                put("radiusMeters", updated.radiusMeters.toDouble())
                put("dwellMinutes", updated.dwellMinutes)
                put("weekOffDay", updated.weekOffDay)
                put("updatedAt", System.currentTimeMillis())
            }
            val (code, _) = httpWriteWithQueue("PUT", "$RTDB_BASE_URL/meta/companies/$slug.json", payload.toString())
            mainHandler.post { onComplete?.invoke(code in 200..299) }
        }
    }

    fun reassignWorkerCompany(
        targetDeviceId: String,
        newCompanyName: String,
        pushCompanyGpsSeed: Boolean = true,
        onComplete: (Boolean) -> Unit
    ) {
        val cleanCompany = formatCompanyDisplayName(newCompanyName)
        val targetSlug = normalizeCompanySlug(cleanCompany)
        val compProfile = getAllCompaniesInstant().find { it.companySlug == targetSlug }

        cachedWorkersMap[targetDeviceId]?.let { cur ->
            cachedWorkersMap[targetDeviceId] = cur.copy(
                companyName = cleanCompany,
                dutyLat = if (pushCompanyGpsSeed && compProfile != null && compProfile.lat > 1.0) compProfile.lat else cur.dutyLat,
                dutyLng = if (pushCompanyGpsSeed && compProfile != null && compProfile.lng > 1.0) compProfile.lng else cur.dutyLng,
                dutyRadiusMeters = if (pushCompanyGpsSeed && compProfile != null) compProfile.radiusMeters else cur.dutyRadiusMeters,
                remoteRefApplied = pushCompanyGpsSeed || cur.remoteRefApplied
            )
        }
        notifyAllInterfacesChanged()

        fastExecutor.execute {
            val patch = JSONObject().apply {
                put("companyName", cleanCompany)
                if (pushCompanyGpsSeed && compProfile != null && compProfile.lat > 1.0) {
                    put("dutyLat", compProfile.lat)
                    put("dutyLng", compProfile.lng)
                    put("dutyRadius", compProfile.radiusMeters.toDouble())
                    put("remoteRefApplied", true)
                }
            }
            val (code, _) = httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/workers/$targetDeviceId/profile.json", patch.toString())
            if (pushCompanyGpsSeed && compProfile != null && compProfile.lat > 1.0) {
                val refObj = JSONObject().apply {
                    put("lat", compProfile.lat)
                    put("lng", compProfile.lng)
                    put("radiusMeters", compProfile.radiusMeters.toDouble())
                    put("companyName", cleanCompany)
                    put("pushedAtMs", System.currentTimeMillis())
                    put("mode", "COMPANY_TRANSFER_SEED")
                    put("clearOldTopology", true)
                }
                httpWriteWithQueue("PUT", "$RTDB_BASE_URL/workers/$targetDeviceId/remote_ref.json", refObj.toString())
            }
            mainHandler.post { onComplete(code in 200..299) }
        }
    }

    fun appendLocalCompanyHistory(oldCompany: String, newCompany: String, note: String = "Switched") {
        val oldClean = oldCompany.trim()
        val newClean = newCompany.trim()
        if (newClean.isBlank() || oldClean.equals(newClean, ignoreCase = true)) return
        val existing = prefs.getString("company_history_json", "[]") ?: "[]"
        val arr = runCatching { JSONArray(existing) }.getOrDefault(JSONArray())
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        arr.put(JSONObject().apply {
            put("from", oldClean)
            put("to", newClean)
            put("date", today)
            put("note", note)
            put("atMs", System.currentTimeMillis())
        })
        val trimmed = JSONArray()
        val startIdx = (arr.length() - 15).coerceAtLeast(0)
        for (i in startIdx until arr.length()) {
            trimmed.put(arr.get(i))
        }
        prefs.edit().putString("company_history_json", trimmed.toString()).apply()
    }

    fun getLocalCompanyHistorySummary(): List<String> {
        val raw = prefs.getString("company_history_json", "[]") ?: "[]"
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<String>()
        for (i in (arr.length() - 1) downTo 0) {
            val o = arr.optJSONObject(i) ?: continue
            val d = o.optString("date", "")
            val from = o.optString("from", "")
            val to = o.optString("to", "")
            if (to.isNotBlank()) {
                out.add(if (from.isNotBlank()) "$d: $from → $to" else "$d: Joined $to")
            }
        }
        return out
    }

    fun archiveWorkerAsLeft(
        targetDeviceId: String,
        reason: String = "LEFT_COMPANY",
        onComplete: (Boolean) -> Unit = {}
    ) {
        val now = System.currentTimeMillis()
        val curComp = cachedWorkersMap[targetDeviceId]?.companyName.orEmpty()
        cachedWorkersMap[targetDeviceId]?.let { cur ->
            cachedWorkersMap[targetDeviceId] = cur.copy(
                employmentStatus = "LEFT_COMPANY",
                leftAtMs = now,
                leftReason = reason,
                archivedCompany = cur.companyName,
                switchSignalType = ""
            )
        }
        notifyAllInterfacesChanged()
        fastExecutor.execute {
            val patch = JSONObject().apply {
                put("employmentStatus", "LEFT_COMPANY")
                put("leftAtMs", now)
                put("leftReason", reason)
                put("archivedCompany", curComp)
                put("switchSignalType", "")
            }
            val (code, _) = httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/workers/$targetDeviceId/profile.json", patch.toString())
            mainHandler.post { onComplete(code in 200..299) }
        }
    }

    fun restoreArchivedWorker(
        targetDeviceId: String,
        onComplete: (Boolean) -> Unit = {}
    ) {
        cachedWorkersMap[targetDeviceId]?.let { cur ->
            cachedWorkersMap[targetDeviceId] = cur.copy(
                employmentStatus = "ACTIVE",
                leftAtMs = 0L,
                leftReason = "",
                switchSignalType = ""
            )
        }
        notifyAllInterfacesChanged()
        fastExecutor.execute {
            val patch = JSONObject().apply {
                put("employmentStatus", "ACTIVE")
                put("leftAtMs", 0L)
                put("leftReason", "")
                put("switchSignalType", "")
            }
            val (code, _) = httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/workers/$targetDeviceId/profile.json", patch.toString())
            mainHandler.post { onComplete(code in 200..299) }
        }
    }

    fun dismissWorkerSwitchSignal(
        targetDeviceId: String,
        onComplete: (Boolean) -> Unit = {}
    ) {
        cachedWorkersMap[targetDeviceId]?.let { cur ->
            cachedWorkersMap[targetDeviceId] = cur.copy(switchSignalType = "")
        }
        notifyAllInterfacesChanged()
        fastExecutor.execute {
            val patch = JSONObject().apply {
                put("switchSignalType", "")
                put("switchSignalDays", 0)
            }
            val (code, _) = httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/workers/$targetDeviceId/profile.json", patch.toString())
            mainHandler.post { onComplete(code in 200..299) }
        }
    }

    fun switchMasterSelfCompany(
        newCompanyName: String,
        lat: Double,
        lng: Double,
        radiusMeters: Float = 150f,
        onComplete: (Boolean) -> Unit = {}
    ) {
        val cleanComp = formatCompanyDisplayName(newCompanyName.ifBlank { "New Company" })
        val curProf = getLocalProfile()
        val oldComp = curProf.companyName
        appendLocalCompanyHistory(oldComp, cleanComp, "Master Switched")

        val store = AttendanceStore(appContext)
        val cfg = store.getConfig()
        val safeRad = radiusMeters.coerceIn(80f, 500f)

        // 1. Register/activate new company in Hub (keeps all old companies & workers intact!)
        saveOrUpdateCompanyInRegistry(
            companyName = cleanComp,
            branchUnit = "Main Unit",
            lat = lat,
            lng = lng,
            radiusMeters = safeRad,
            dwellMinutes = cfg.dwellMinutes,
            weekOffDay = cfg.weekOffDay,
            setAsActiveFilter = true
        )

        // 2. Update self GPS & clear ONLY old company's Spatial AI / Room pin (NEVER HajriRecords!)
        if (lat != 0.0 && lng != 0.0) {
            store.saveDutyLocation(lat, lng, safeRad)
            CompanyRoomGuard.clearRoomExclusionSpot(appContext)
            SpatialReinforcementEngine.clearLearnedTopology(appContext)
            SpatialReinforcementEngine.registerSoftSeedReference(appContext, lat, lng, isManualLock = true)
            AutonomousFactoryMapper.markCurrentWorkplaceAsVerified(appContext)
            GeofenceHelper.registerDutyGeofence(appContext, lat, lng, safeRad, cfg.dwellMinutes) {}
        }

        // 3. Save local profile cleanly (does NOT overwrite old company's workers!)
        prefs.edit()
            .putString("company_name", cleanComp)
            .apply()
        val myId = deviceId()
        cachedWorkersMap[myId]?.let { existing ->
            cachedWorkersMap[myId] = existing.copy(
                companyName = cleanComp,
                dutyLat = if (lat != 0.0) lat else existing.dutyLat,
                dutyLng = if (lng != 0.0) lng else existing.dutyLng,
                dutyRadiusMeters = safeRad
            )
        }
        notifyAllInterfacesChanged()
        syncAllLocalRecords()
        mainHandler.post { onComplete(true) }
    }


    /**
     * Supervised AI Teaching: Master teaches the AI that a worker's current 0-step/seed-echo state
     * is actually in the Company Room ("ROOM"), Outside ("OUTSIDE"), or on the Machine Floor ("FLOOR").
     * Updates in-memory cache in 0ms and persists to Firebase /remote_settings & /profile!
     */
    fun teachAiWorkerZoneOverride(
        targetDeviceId: String,
        learnedZone: String, // "ROOM", "OUTSIDE", "FLOOR"
        onComplete: (Boolean) -> Unit
    ) {
        cachedWorkersMap[targetDeviceId]?.let { cur ->
            val newScore = when (learnedZone) {
                "ROOM" -> 12
                "OUTSIDE" -> 4
                else -> 88
            }
            val isRoomTeach = learnedZone == "ROOM"
            val newInside = learnedZone != "OUTSIDE"
            val clearOverride = if (isRoomTeach) "ROOM" else ""
            cachedWorkersMap[targetDeviceId] = cur.copy(
                aiLearnedZoneOverride = clearOverride,
                hasLockedRoomPin = isRoomTeach,
                roomMode = if (isRoomTeach) 1 else 3,
                isSeedEchoZeroSteps = false,
                isResident = isRoomTeach,
                insideZone = newInside,
                aiScore = newScore,
                aiMode = when (learnedZone) {
                    "ROOM" -> "ROOM/REST CLUSTER (88/100) · AI Supervised: Verified in Company Room"
                    "OUTSIDE" -> "OUTSIDE PERIMETER (96/100) · AI Supervised: Verified Outside Company (Commuter)"
                    else -> "WORK CLUSTER (88/100) · AI Supervised: Verified on Machine Floor"
                }
            )
        }
        notifyAllInterfacesChanged()

        fastExecutor.execute {
            val now = System.currentTimeMillis()
            val cur = cachedWorkersMap[targetDeviceId]
            val isRoomTeach = learnedZone == "ROOM"
            val settingsPatch = JSONObject().apply {
                put("aiLearnedZoneOverride", if (isRoomTeach) "ROOM" else "")
                put("lockCurrentAsRoomPin", isRoomTeach)
                put("roomMode", if (isRoomTeach) 1 else 3)
                if (isRoomTeach && cur != null && cur.lastLat != 0.0) {
                    put("roomPinLat", cur.lastLat)
                    put("roomPinLng", cur.lastLng)
                }
                put("pushedAtMs", now)
            }
            httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/workers/$targetDeviceId/remote_settings.json", settingsPatch.toString())

            val profPatch = JSONObject().apply {
                put("aiLearnedZoneOverride", if (isRoomTeach) "ROOM" else "")
                put("roomMode", if (isRoomTeach) 1 else 3)
                put("isResident", isRoomTeach)
                put("hasLockedRoomPin", isRoomTeach)
                if (cur != null) {
                    put("aiScore", cur.aiScore)
                    put("aiMode", cur.aiMode)
                    put("insideZone", cur.insideZone)
                }
            }
            val (code, _) = httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/workers/$targetDeviceId/profile.json", profPatch.toString())
            mainHandler.post { onComplete(code in 200..299) }
        }
    }

    fun deduplicateRepeatedName(raw: String): String {
        val tokens = raw.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (tokens.isEmpty()) return raw.trim()
        val dedup = if (tokens.size >= 2 && tokens.size % 2 == 0) {
            val half = tokens.size / 2
            val firstHalf = tokens.subList(0, half).map { it.lowercase(Locale.US) }
            val secondHalf = tokens.subList(half, tokens.size).map { it.lowercase(Locale.US) }
            if (firstHalf == secondHalf) tokens.subList(0, half) else tokens
        } else {
            tokens
        }
        return dedup.joinToString(" ") { w ->
            w.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
        }
    }

    fun deleteCompanyFromRegistry(
        companySlug: String,
        reassignWorkersToCompany: String? = null,
        onComplete: (Boolean) -> Unit = {}
    ) {
        val cleanSlug = companySlug.trim().lowercase(Locale.US)
        if (cleanSlug.isBlank()) {
            onComplete(false)
            return
        }
        cachedCompaniesMap.remove(cleanSlug)
        if (getActiveCompanyFilterSlug() == cleanSlug) {
            setActiveCompanyFilterSlug("__ALL__")
        }
        val affectedWorkers = cachedWorkersMap.values.filter { normalizeCompanySlug(it.companyName) == cleanSlug }
        if (!reassignWorkersToCompany.isNullOrBlank()) {
            val targetName = formatCompanyDisplayName(reassignWorkersToCompany)
            for (w in affectedWorkers) {
                reassignWorkerCompany(w.deviceId, targetName, pushCompanyGpsSeed = true) {}
            }
        }
        notifyAllInterfacesChanged()
        fastExecutor.execute {
            val (code, _) = httpWriteWithQueue("DELETE", "$RTDB_BASE_URL/companies/$cleanSlug.json", null)
            mainHandler.post { onComplete(code in 200..299) }
        }
    }

    fun deleteWorkerNodeFromFirebase(targetDeviceId: String, onComplete: (Boolean) -> Unit) {
        cachedWorkersMap.remove(targetDeviceId)
        notifyAllInterfacesChanged()
        fastExecutor.execute {
            val (code, _) = httpWriteWithQueue("DELETE", "$RTDB_BASE_URL/workers/$targetDeviceId.json", null)
            mainHandler.post { onComplete(code in 200..299) }
        }
    }

    @SuppressLint("HardwareIds")
    fun deviceId(): String {
        val raw = runCatching {
            Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()
        val clean = raw.filter { it.isLetterOrDigit() }
        return if (clean.isNotEmpty()) "w_$clean" else "w_default"
    }

    fun getLocalProfile(): WorkerProfileInfo {
        val devId = deviceId()
        val encName = prefs.getString("worker_name_enc", null)
        val encPhone = prefs.getString("worker_phone_enc", null)
        val decName = EmployeeProfileVault.decrypt(appContext, encName).ifBlank {
            prefs.getString("worker_name_plain", "") ?: ""
        }
        val decPhone = EmployeeProfileVault.decrypt(appContext, encPhone).ifBlank {
            prefs.getString("worker_phone_plain", "") ?: ""
        }
        val company = prefs.getString("company_name", "") ?: ""
        val role = prefs.getString("worker_role", "Worker • Auto Shift") ?: "Worker • Auto Shift"
        val model = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        val registered = prefs.getBoolean("profile_registered_v10", false) && decName.isNotBlank()
        return WorkerProfileInfo(
            deviceId = devId,
            name = decName.ifBlank { autoDetectDeviceOwnerName() },
            phone = decPhone,
            companyName = company,
            role = role,
            deviceModel = model,
            isRegistered = registered
        )
    }

    fun saveLocalProfile(name: String, phone: String, companyName: String, role: String = "Worker • Auto Shift") {
        val cleanName = name.trim().ifBlank { autoDetectDeviceOwnerName() }
        val cleanPhone = phone.trim()
        val cleanCompany = companyName.trim().ifBlank { "Saboo Silk Mills" }
        prefs.edit()
            .putString("worker_name_enc", runCatching { EmployeeProfileVault.encrypt(appContext, cleanName) }.getOrDefault(""))
            .putString("worker_phone_enc", runCatching { EmployeeProfileVault.encrypt(appContext, cleanPhone) }.getOrDefault(""))
            .putString("worker_name_plain", cleanName)
            .putString("worker_phone_plain", cleanPhone)
            .putString("company_name", cleanCompany)
            .putString("worker_role", role)
            .putBoolean("profile_registered_v10", true)
            .commit()

        if (!BuildConfig.IS_MASTER_APP) {
            runCatching {
                val targetSlug = normalizeCompanySlug(cleanCompany)
                val matchedComp = getAllCompaniesInstant().find { it.companySlug == targetSlug && it.lat > 1.0 && it.lng > 1.0 }
                if (matchedComp != null) {
                    val store = AttendanceStore(appContext)
                    val curCfg = store.getConfig()
                    val curDist = if (curCfg.isSet && curCfg.lat > 1.0) {
                        store.calculateDistanceMeters(curCfg.lat, curCfg.lng, matchedComp.lat, matchedComp.lng)
                    } else 999_999f
                    if (!curCfg.isSet || curDist > 35_000f) {
                        store.saveDutyLocation(matchedComp.lat, matchedComp.lng, matchedComp.radiusMeters)
                        AutonomousFactoryMapper.markCurrentWorkplaceAsVerified(appContext)
                    }
                }
            }
        }

        val myId = deviceId()
        cachedWorkersMap[myId]?.let { existing ->
            cachedWorkersMap[myId] = existing.copy(
                name = cleanName,
                phone = cleanPhone,
                companyName = cleanCompany,
                role = role
            )
        }
        notifyAllInterfacesChanged()
        PermanentHajriVault.backupAsync(appContext)
        syncAllLocalRecords()
        if (BuildConfig.IS_MASTER_APP) {
            broadcastMasterCompanyConfig(cleanCompany)
        }
    }

    fun syncProfile(name: String, phone: String) {
        val cur = getLocalProfile()
        saveLocalProfile(name, phone, cur.companyName, cur.role)
    }

    fun autoDetectDeviceOwnerName(): String {
        val maker = Build.MANUFACTURER.replaceFirstChar { it.uppercase(Locale.US) }
        val model = Build.MODEL
        return if (model.startsWith(maker, ignoreCase = true)) model else "$maker $model"
    }

    fun autoFetchCompanyAndAreaName(onResult: (String, Double?, Double?) -> Unit) {
        fastExecutor.execute {
            var company = prefs.getString("company_name", "") ?: ""
            var masterLat: Double? = null
            var masterLng: Double? = null

            val store = AttendanceStore(appContext)
            val cfg = store.getConfig()
            val dutyPrefs = appContext.getSharedPreferences("auto_hajri_pro_prefs", Context.MODE_PRIVATE)
            val liveLat = dutyPrefs.getString("last_live_lat", null)?.toDoubleOrNull()
                ?: (if (cfg.isSet) cfg.lat else 0.0)
            val liveLng = dutyPrefs.getString("last_live_lng", null)?.toDoubleOrNull()
                ?: (if (cfg.isSet) cfg.lng else 0.0)
            val hasLiveGps = liveLat > 1.0 && liveLng > 1.0

            // 1. Check all registered companies in /meta/companies for a within-250m proximity match!
            val allComps = getAllCompaniesInstant()
            if (hasLiveGps) {
                val nearbyComp = allComps.find { c ->
                    c.lat > 1.0 && c.lng > 1.0 &&
                        store.calculateDistanceMeters(liveLat, liveLng, c.lat, c.lng) <= maxOf(250f, c.radiusMeters * 1.5f)
                }
                if (nearbyComp != null) {
                    if (company.isBlank()) company = nearbyComp.companyName
                    masterLat = nearbyComp.lat
                    masterLng = nearbyComp.lng
                }
            }

            // 2. Only fall back to /meta/company_config.json if Master App OR worker has no live GPS yet OR is within 250m of it!
            val (_, metaRaw) = httpRequest("GET", "$RTDB_BASE_URL/meta/company_config.json", null)
            if (!metaRaw.isNullOrBlank() && metaRaw != "null") {
                runCatching {
                    val obj = JSONObject(metaRaw)
                    val remoteCompany = obj.optString("companyName", "")
                    val rLat = obj.optDouble("lat", 0.0)
                    val rLng = obj.optDouble("lng", 0.0)
                    val isNearMetaCompany = !hasLiveGps || BuildConfig.IS_MASTER_APP ||
                        (rLat != 0.0 && rLng != 0.0 && store.calculateDistanceMeters(liveLat, liveLng, rLat, rLng) <= 260f)
                    if (isNearMetaCompany) {
                        if (remoteCompany.isNotBlank() && company.isBlank()) {
                            company = remoteCompany
                        }
                        if (rLat != 0.0 && rLng != 0.0 && masterLat == null) {
                            masterLat = rLat
                            masterLng = rLng
                        }
                    }
                }
            }

            // 3. If worker is at a new location (>250m away from registered companies), use their own live GPS & local POI name!
            if (hasLiveGps && masterLat == null) {
                masterLat = liveLat
                masterLng = liveLng
                AutonomousFactoryMapper.triggerAsyncOsmBuildingAndPoiDiscovery(appContext, store, liveLat, liveLng)
                val mapperPrefs = appContext.getSharedPreferences("auto_hajri_autonomous_mapper_v111", Context.MODE_PRIVATE)
                val osmDiscovered = mapperPrefs.getString("auto_discovered_company", "")?.trim().orEmpty()
                if (osmDiscovered.isNotBlank() && company.isBlank()) {
                    company = osmDiscovered
                }
            }

            if (company.isBlank() && hasLiveGps) {
                runCatching {
                    @Suppress("DEPRECATION")
                    val list = Geocoder(appContext, Locale.getDefault()).getFromLocation(liveLat, liveLng, 1)
                    if (!list.isNullOrEmpty()) {
                        val addr = list[0]
                        val feat = addr.featureName?.takeIf { it.length > 3 && !it.all { ch -> ch.isDigit() } }.orEmpty()
                        val area = addr.subLocality ?: addr.thoroughfare ?: addr.locality ?: ""
                        company = feat.ifBlank { if (area.isNotBlank()) "$area Industrial Unit" else "" }
                    }
                }
            }

            val (_, swarmRaw) = httpRequest("GET", "$RTDB_BASE_URL/meta/spatial_swarm_map.json", null)
            if (!swarmRaw.isNullOrBlank() && swarmRaw != "null") {
                runCatching {
                    val swarmObj = JSONObject(swarmRaw)
                    val sLat = swarmObj.optDouble("convergedLat", 0.0)
                    val sLng = swarmObj.optDouble("convergedLng", 0.0)
                    val nearSwarm = !hasLiveGps || (sLat != 0.0 && sLng != 0.0 && store.calculateDistanceMeters(liveLat, liveLng, sLat, sLng) <= 260f)
                    if (nearSwarm) {
                        SpatialReinforcementEngine.mergeSwarmConsensusFromFirebase(appContext, store, swarmObj)
                        if (sLat != 0.0 && sLng != 0.0 && masterLat == null) {
                            masterLat = sLat
                            masterLng = sLng
                        }
                    }
                }
            }

            if (company.isNotBlank() && prefs.getString("company_name", "").isNullOrBlank()) {
                prefs.edit().putString("company_name", company).apply()
            }
            mainHandler.post { onResult(company, masterLat, masterLng) }
        }
    }

    fun broadcastMasterCompanyConfig(companyName: String) {
        val store = AttendanceStore(appContext)
        val cfg = store.getConfig()
        saveOrUpdateCompanyInRegistry(
            companyName = companyName.ifBlank { "Saboo Silk Mills" },
            branchUnit = "Primary Factory Unit",
            lat = cfg.lat,
            lng = cfg.lng,
            radiusMeters = cfg.radiusMeters,
            dwellMinutes = cfg.dwellMinutes,
            weekOffDay = cfg.weekOffDay,
            setAsActiveFilter = false
        )
        fastExecutor.execute {
            runCatching {
                val payload = JSONObject().apply {
                    put("companyName", companyName.ifBlank { "Saboo Silk Mills" })
                    put("lat", cfg.lat)
                    put("lng", cfg.lng)
                    put("radiusMeters", cfg.radiusMeters.toDouble())
                    put("dwellMinutes", cfg.dwellMinutes)
                    put("weekOffDay", cfg.weekOffDay)
                    put("updatedAt", System.currentTimeMillis())
                }
                httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/meta/company_config.json", payload.toString())
            }
        }
    }

    fun restoreFromCloudIfNeeded(onRestored: ((Int, Boolean) -> Unit)? = null) {
        fastExecutor.execute {
            var restoredRecords = 0
            var restoredProfile = false
            runCatching {
                val devId = deviceId()
                val (code, raw) = httpRequest("GET", "$RTDB_BASE_URL/workers/$devId.json", null)
                if (code in 200..299 && !raw.isNullOrBlank() && raw != "null") {
                    val root = JSONObject(raw)
                    val prof = root.optJSONObject("profile")
                    if (prof != null) {
                        val rName = prof.optString("name", "")
                        val rPhone = prof.optString("phone", "")
                        val rCompany = prof.optString("companyName", "")
                        val rRole = prof.optString("role", "Worker • Auto Shift")
                        if (rName.isNotBlank() && !prefs.getBoolean("profile_registered_v10", false)) {
                            prefs.edit()
                                .putString("worker_name_plain", rName)
                                .putString("worker_phone_plain", rPhone)
                                .putString("company_name", rCompany)
                                .putString("worker_role", rRole)
                                .putBoolean("profile_registered_v10", true)
                                .apply()
                            restoredProfile = true
                        }
                        val dutyPrefs = appContext.getSharedPreferences("auto_hajri_pro_prefs", Context.MODE_PRIVATE)
                        val rLat = prof.optDouble("dutyLat", 0.0)
                        val rLng = prof.optDouble("dutyLng", 0.0)
                        if (!dutyPrefs.getBoolean("duty_set", false) && rLat != 0.0 && rLng != 0.0) {
                            dutyPrefs.edit()
                                .putBoolean("duty_set", true)
                                .putString("duty_lat", rLat.toString())
                                .putString("duty_lng", rLng.toString())
                                .putFloat("duty_radius", prof.optDouble("dutyRadius", 150.0).toFloat())
                                .putInt("dwell_minutes", prof.optInt("dwellMinutes", 15))
                                .putInt("week_off", prof.optInt("weekOffDay", 0))
                                .apply()
                        }
                    }

                    val recsObj = root.optJSONObject("records")
                    if (recsObj != null) {
                        val db = LocalAttendanceDatabase(appContext)
                        try {
                            val keys = recsObj.keys()
                            while (keys.hasNext()) {
                                val d = keys.next()
                                val rObj = recsObj.optJSONObject(d) ?: continue
                                if (db.get(d) == null) {
                                    db.save(
                                        HajriRecord(
                                            date = d,
                                            dayMarked = rObj.optBoolean("dayMarked", false),
                                            dayTime = rObj.optString("dayTime", ""),
                                            nightMarked = rObj.optBoolean("nightMarked", false),
                                            nightTime = rObj.optString("nightTime", ""),
                                            status = rObj.optString("status", "PRESENT"),
                                            note = rObj.optString("note", "")
                                        )
                                    )
                                    restoredRecords++
                                }
                            }
                        } finally {
                            db.close()
                        }
                    }
                }
            }
            if (restoredRecords > 0 || restoredProfile) {
                PermanentHajriVault.backupAsync(appContext)
                notifyAllInterfacesChanged()
            }
            mainHandler.post { onRestored?.invoke(restoredRecords, restoredProfile) }
        }
    }

    fun deleteRemoteRecord(dateStr: String) {
        val myId = deviceId()
        cachedWorkersMap[myId]?.let { cur ->
            val newMap = cur.recordsMap.toMutableMap().apply { remove(dateStr) }
            cachedWorkersMap[myId] = recomputeWorkerNodeTotals(cur, newMap)
        }
        notifyAllInterfacesChanged()
        fastExecutor.execute {
            runCatching {
                httpWriteWithQueue("DELETE", "$RTDB_BASE_URL/workers/$myId/records/$dateStr.json", null)
                pushProfileSummaryNow()
            }
        }
    }

    fun overrideRemoteWorkerDateRecord(
        targetDeviceId: String,
        dateStr: String,
        newStatus: String,
        existingInTime: String,
        onComplete: (Boolean) -> Unit
    ) {
        val dayMarked = newStatus == "PRESENT_DAY" || newStatus == "DOUBLE" || newStatus == "SHIFT_CHANGE"
        val nightMarked = newStatus == "PRESENT_NIGHT" || newStatus == "DOUBLE"
        val cleanStatus = when (newStatus) {
            "PRESENT_DAY", "PRESENT_NIGHT" -> "PRESENT"
            else -> newStatus
        }
        val dTime = if (dayMarked) existingInTime.takeIf { it.isNotBlank() && it != "Waiting" } ?: "08:05 AM" else ""
        val nTime = if (nightMarked) "08:15 PM" else ""
        val note = when (newStatus) {
            "DOUBLE" -> "Double Hajri PP (Verified by Master Admin)"
            "PRESENT_DAY" -> "Day Shift P (Verified by Master Admin)"
            "PRESENT_NIGHT" -> "Night Shift P (Verified by Master Admin)"
            "SHIFT_CHANGE" -> "Shift Change ⇄ (Verified by Master Admin)"
            "ABSENT" -> "Absent A (Marked by Master Admin)"
            else -> "Updated by Master Admin"
        }

        val updatedRec = if (newStatus == "CLEAR") null else HajriRecord(
            date = dateStr,
            dayMarked = dayMarked,
            dayTime = dTime,
            nightMarked = nightMarked,
            nightTime = nTime,
            status = cleanStatus,
            note = note
        )

        cachedWorkersMap[targetDeviceId]?.let { cur ->
            val newMap = linkedMapOf<String, HajriRecord>().apply {
                putAll(cur.recordsMap)
                if (updatedRec == null) remove(dateStr) else put(dateStr, updatedRec)
            }
            cachedWorkersMap[targetDeviceId] = recomputeWorkerNodeTotals(cur, newMap)
        }
        if (targetDeviceId == deviceId()) {
            val store = AttendanceStore(appContext)
            if (updatedRec == null) {
                store.deleteRecordLocallyOnly(dateStr)
            } else {
                store.applyMasterRecordOverride(updatedRec)
            }
        }
        notifyAllInterfacesChanged()

        fastExecutor.execute {
            val now = System.currentTimeMillis()
            if (updatedRec == null) {
                httpWriteWithQueue("DELETE", "$RTDB_BASE_URL/workers/$targetDeviceId/records/$dateStr.json", null)
                val ov = JSONObject().apply {
                    put("action", "CLEAR")
                    put("overrideAtMs", now)
                }
                val (c, _) = httpWriteWithQueue("PUT", "$RTDB_BASE_URL/workers/$targetDeviceId/record_overrides/$dateStr.json", ov.toString())
                mainHandler.post { onComplete(c in 200..299) }
                return@execute
            }

            val recJson = recordToJson(updatedRec)
            val (code1, _) = httpWriteWithQueue("PUT", "$RTDB_BASE_URL/workers/$targetDeviceId/records/$dateStr.json", recJson.toString())

            val ovJson = JSONObject(recJson.toString()).apply {
                put("action", "SET")
                put("overrideAtMs", now)
            }
            httpWriteWithQueue("PUT", "$RTDB_BASE_URL/workers/$targetDeviceId/record_overrides/$dateStr.json", ovJson.toString())

            val nodeNow = cachedWorkersMap[targetDeviceId]
            val profPatch = JSONObject().apply {
                put("todayStatus", nodeNow?.todayStatus ?: cleanStatus)
                put("nightTime", nTime)
                if (nodeNow != null) {
                    put("totalUnits", nodeNow.totalUnits)
                    put("doubleCount", nodeNow.doubleCount)
                    put("shiftChangeCount", nodeNow.shiftChangeCount)
                    put("absentCount", nodeNow.absentCount)
                }
            }
            httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/workers/$targetDeviceId/profile.json", profPatch.toString())
            mainHandler.post { onComplete(code1 in 200..299) }
        }
    }

    fun pushRemoteWorkerSystemSettings(
        targetDeviceId: String,
        roomMode: Int,
        lockCurrentSpotAsRoomPin: Boolean,
        workerLiveLat: Double,
        workerLiveLng: Double,
        radiusMeters: Float,
        dwellMinutes: Int,
        weekOffDay: Int,
        freezeWorkerEdit: Boolean,
        onComplete: (Boolean) -> Unit
    ) {
        val effectiveResident = (roomMode == 1 || roomMode == 2) || (roomMode != 3 && lockCurrentSpotAsRoomPin)
        val clearStuckRoom = roomMode == 3 && !lockCurrentSpotAsRoomPin
        cachedWorkersMap[targetDeviceId]?.let { cur ->
            cachedWorkersMap[targetDeviceId] = cur.copy(
                roomMode = roomMode,
                isResident = effectiveResident,
                hasLockedRoomPin = if (clearStuckRoom) false else (lockCurrentSpotAsRoomPin || cur.hasLockedRoomPin),
                aiLearnedZoneOverride = if (clearStuckRoom) "" else cur.aiLearnedZoneOverride,
                dutyRadiusMeters = radiusMeters,
                dwellMinutes = dwellMinutes,
                weekOffDay = weekOffDay,
                workerSettingsLockedByMaster = freezeWorkerEdit
            )
        }
        notifyAllInterfacesChanged()

        fastExecutor.execute {
            val now = System.currentTimeMillis()
            val payload = JSONObject().apply {
                put("roomMode", roomMode)
                put("lockCurrentAsRoomPin", lockCurrentSpotAsRoomPin)
                if (clearStuckRoom) {
                    put("aiLearnedZoneOverride", "")
                }
                put("roomPinLat", workerLiveLat)
                put("roomPinLng", workerLiveLng)
                put("radiusMeters", radiusMeters.toDouble())
                put("dwellMinutes", dwellMinutes)
                put("weekOffDay", weekOffDay)
                put("freezeWorkerEdit", freezeWorkerEdit)
                put("pushedAtMs", now)
            }
            val (code, _) = httpWriteWithQueue("PUT", "$RTDB_BASE_URL/workers/$targetDeviceId/remote_settings.json", payload.toString())
            val profPatch = JSONObject().apply {
                put("roomMode", roomMode)
                put("isResident", effectiveResident)
                if (clearStuckRoom) {
                    put("hasLockedRoomPin", false)
                    put("aiLearnedZoneOverride", "")
                }
                put("dutyRadius", radiusMeters.toDouble())
                put("dwellMinutes", dwellMinutes)
                put("weekOffDay", weekOffDay)
                put("workerSettingsLockedByMaster", freezeWorkerEdit)
            }
            httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/workers/$targetDeviceId/profile.json", profPatch.toString())
            mainHandler.post { onComplete(code in 200..299) }
        }
    }

    /**
     * V11.38: 1-Tap Master Reset — clears all stuck aiLearnedZoneOverride="ROOM",
     * false isResident=true, and accidental room pins across Firebase RTDB so commuters
     * immediately display their real GPS location instead of fake "Company Room".
     */
    fun resetAllStuckRoomFlags(onComplete: (Int) -> Unit) {
        val targets = cachedWorkersMap.values.filter { w ->
            w.isResident || w.hasLockedRoomPin || w.aiLearnedZoneOverride == "ROOM" || w.roomMode != 3
        }
        if (targets.isEmpty()) {
            mainHandler.post { onComplete(0) }
            return
        }
        for (w in targets) {
            cachedWorkersMap[w.deviceId] = w.copy(
                roomMode = 3,
                isResident = false,
                hasLockedRoomPin = false,
                aiLearnedZoneOverride = "",
                isSeedEchoZeroSteps = false,
                todayBadge = if (w.todayBadge == "🏠") "·" else w.todayBadge
            )
        }
        notifyAllInterfacesChanged()

        fastExecutor.execute {
            val now = System.currentTimeMillis()
            var count = 0
            for (w in targets) {
                val id = w.deviceId
                val remPatch = JSONObject().apply {
                    put("roomMode", 3)
                    put("lockCurrentAsRoomPin", false)
                    put("aiLearnedZoneOverride", "")
                    put("pushedAtMs", now)
                }
                val profPatch = JSONObject().apply {
                    put("roomMode", 3)
                    put("isResident", false)
                    put("hasLockedRoomPin", false)
                    put("aiLearnedZoneOverride", "")
                }
                httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/workers/$id/remote_settings.json", remPatch.toString())
                httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/workers/$id/profile.json", profPatch.toString())
                count++
            }
            mainHandler.post { onComplete(count) }
        }
    }

    /**
     * V11.39: Master -> Worker 100% In-App Hindi Voice Fix Trigger (No WhatsApp needed).
     */
    fun sendRemoteHindiVoiceFix(targetDeviceId: String, workerName: String, onComplete: (Boolean) -> Unit = {}) {
        fastExecutor.execute {
            val now = System.currentTimeMillis()
            val patch = JSONObject().apply {
                put("voiceFixTriggerMs", now)
                put("voiceFixWorkerName", workerName)
                put("pushedAtMs", now)
            }
            val (code, _) = httpWriteWithQueue(
                "PATCH",
                "$RTDB_BASE_URL/workers/$targetDeviceId/remote_settings.json",
                patch.toString()
            )
            mainHandler.post { onComplete(code in 200..299) }
        }
    }

    fun syncRecord(record: HajriRecord) {
        val myId = deviceId()
        cachedWorkersMap[myId]?.let { cur ->
            val newMap = linkedMapOf<String, HajriRecord>().apply {
                putAll(cur.recordsMap)
                put(record.date, record)
            }
            cachedWorkersMap[myId] = recomputeWorkerNodeTotals(cur, newMap)
        }
        notifyAllInterfacesChanged()
        fastExecutor.execute {
            runCatching {
                val recJson = recordToJson(record)
                httpWriteWithQueue("PUT", "$RTDB_BASE_URL/workers/$myId/records/${record.date}.json", recJson.toString())
                pushProfileSummaryNow()
            }
        }
    }

    fun syncAllLocalRecords() {
        bgExecutor.execute {
            runCatching {
                pushProfileSummaryNow()
                val devId = deviceId()
                val db = LocalAttendanceDatabase(appContext)
                val all = try {
                    db.getAllRecords()
                } finally {
                    db.close()
                }
                if (all.isNotEmpty()) {
                    val mapJson = JSONObject()
                    for (r in all) {
                        mapJson.put(r.date, recordToJson(r))
                    }
                    val payloadStr = mapJson.toString()
                    val deltaPrefs = appContext.getSharedPreferences("auto_hajri_v116_opt", Context.MODE_PRIVATE)
                    val payloadHash = payloadStr.hashCode().toString()
                    val lastHash = deltaPrefs.getString("last_records_sync_hash", "") ?: ""
                    val lastSyncMs = deltaPrefs.getLong("last_records_sync_ms", 0L)
                    if (payloadHash == lastHash && (System.currentTimeMillis() - lastSyncMs) < 6L * 3600_000L) {
                        return@runCatching
                    }
                    deltaPrefs.edit()
                        .putString("last_records_sync_hash", payloadHash)
                        .putLong("last_records_sync_ms", System.currentTimeMillis())
                        .apply()
                    httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/workers/$devId/records.json", mapJson.toString())
                }
            }
        }
    }

    private fun pullAndApplyMasterRemoteReferenceAndRules(): Boolean {
        var anyApplied = false
        runCatching {
            val devId = deviceId()
            val store = AttendanceStore(appContext)
            val dutyPrefs = appContext.getSharedPreferences("auto_hajri_pro_prefs", Context.MODE_PRIVATE)
            val lastAppliedRefEpoch = dutyPrefs.getLong("applied_remote_ref_epoch", 0L)

            val (sCode, sRaw) = httpRequest("GET", "$RTDB_BASE_URL/workers/$devId/remote_settings.json", null)
            if (sCode in 200..299 && !sRaw.isNullOrBlank() && sRaw != "null") {
                val sObj = JSONObject(sRaw)
                // V11.39: Check for Master's In-App Hindi Voice Fix trigger (works for all workers, zero WhatsApp)
                val vFixMs = sObj.optLong("voiceFixTriggerMs", 0L)
                if (vFixMs > dutyPrefs.getLong("applied_voice_fix_ms", 0L)) {
                    dutyPrefs.edit().putLong("applied_voice_fix_ms", vFixMs).apply()
                    WorkerVoicePromptManager.triggerRemoteVoiceAlertFromBackground(
                        appContext,
                        sObj.optString("voiceFixWorkerName", "")
                    )
                }
                val sEpoch = sObj.optLong("pushedAtMs", 0L)
                if (sEpoch > dutyPrefs.getLong("applied_remote_settings_epoch", 0L)) {
                    val newRoomMode = sObj.optInt("roomMode", -1)
                    if (newRoomMode in 0..3) {
                        CompanyRoomGuard.setMode(appContext, newRoomMode)
                    }
                    if (sObj.optBoolean("lockCurrentAsRoomPin", false)) {
                        val rPinLat = sObj.optDouble("roomPinLat", 0.0)
                        val rPinLng = sObj.optDouble("roomPinLng", 0.0)
                        if (rPinLat != 0.0 && rPinLng != 0.0) {
                            CompanyRoomGuard.saveRoomPin(appContext, rPinLat, rPinLng, 26f)
                        }
                    }
                    val newDwell = sObj.optInt("dwellMinutes", store.getConfig().dwellMinutes)
                    val newWeekOff = sObj.optInt("weekOffDay", store.getConfig().weekOffDay)
                    val newRad = sObj.optDouble("radiusMeters", store.getConfig().radiusMeters.toDouble()).toFloat()
                    store.saveProtectionRules(newRad, newDwell, newWeekOff)
                    dutyPrefs.edit()
                        .putBoolean("worker_settings_locked_by_master", sObj.optBoolean("freezeWorkerEdit", false))
                        .putLong("applied_remote_settings_epoch", sEpoch)
                        .apply()
                    anyApplied = true
                }
            }

            val (oCode, oRaw) = httpRequest("GET", "$RTDB_BASE_URL/workers/$devId/record_overrides.json", null)
            if (oCode in 200..299 && !oRaw.isNullOrBlank() && oRaw != "null") {
                val oRoot = JSONObject(oRaw)
                val oKeys = oRoot.keys()
                while (oKeys.hasNext()) {
                    val dKey = oKeys.next()
                    val oItem = oRoot.optJSONObject(dKey) ?: continue
                    val oEpoch = oItem.optLong("overrideAtMs", 0L)
                    val appliedKey = "applied_override_${dKey}"
                    if (oEpoch > dutyPrefs.getLong(appliedKey, 0L)) {
                        val action = oItem.optString("action", "SET")
                        if (action == "CLEAR") {
                            store.deleteRecordLocallyOnly(dKey)
                        } else {
                            store.applyMasterRecordOverride(
                                HajriRecord(
                                    date = dKey,
                                    dayMarked = oItem.optBoolean("dayMarked", true),
                                    dayTime = oItem.optString("dayTime", "08:00 AM"),
                                    nightMarked = oItem.optBoolean("nightMarked", false),
                                    nightTime = oItem.optString("nightTime", ""),
                                    status = oItem.optString("status", "PRESENT"),
                                    note = oItem.optString("note", "Edited by Master Admin")
                                )
                            )
                        }
                        dutyPrefs.edit().putLong(appliedKey, oEpoch).apply()
                        anyApplied = true
                    }
                }
            }

            val (wCode, wRaw) = httpRequest("GET", "$RTDB_BASE_URL/workers/$devId/remote_ref.json", null)
            if (wCode in 200..299 && !wRaw.isNullOrBlank() && wRaw != "null") {
                val refObj = JSONObject(wRaw)
                val refEpoch = refObj.optLong("pushedAtMs", 0L)
                val rLat = refObj.optDouble("lat", 0.0)
                val rLng = refObj.optDouble("lng", 0.0)
                val rRad = refObj.optDouble("radiusMeters", 150.0).toFloat()
                val transferredCompany = refObj.optString("companyName", "")
                if (transferredCompany.isNotBlank()) {
                    prefs.edit().putString("company_name", transferredCompany).apply()
                }
                if (refEpoch > lastAppliedRefEpoch && rLat != 0.0 && rLng != 0.0) {
                    if (refObj.optBoolean("clearOldTopology", false)) {
                        CompanyRoomGuard.clearRoomExclusionSpot(appContext)
                        SpatialReinforcementEngine.clearLearnedTopology(appContext)
                    }
                    store.saveDutyLocation(rLat, rLng, rRad)
                    SpatialReinforcementEngine.registerSoftSeedReference(appContext, rLat, rLng, isManualLock = false)
                    dutyPrefs.edit().putLong("applied_remote_ref_epoch", refEpoch).apply()
                    GeofenceHelper.registerDutyGeofence(appContext, rLat, rLng, rRad, store.getConfig().dwellMinutes) {}
                    anyApplied = true
                }
            }

            val (mCode, mRaw) = httpRequest("GET", "$RTDB_BASE_URL/meta/company_config.json", null)
            if (mCode in 200..299 && !mRaw.isNullOrBlank() && mRaw != "null") {
                val metaObj = JSONObject(mRaw)
                val fleetEpoch = metaObj.optLong("fleetRefEpochMs", 0L)
                val fLat = metaObj.optDouble("lat", 0.0)
                val fLng = metaObj.optDouble("lng", 0.0)
                val fRad = metaObj.optDouble("radiusMeters", 150.0).toFloat()
                val targetCompanySlug = metaObj.optString("targetCompanySlug", "__ALL__")
                val myCompanySlug = normalizeCompanySlug(getLocalProfile().companyName)
                val mapperPrefs = appContext.getSharedPreferences("auto_hajri_autonomous_mapper_v111", Context.MODE_PRIVATE)
                val pendingOtherCompany = mapperPrefs.getBoolean("pending_other_company_migration", false)
                val matchesMyCompany = !pendingOtherCompany && (targetCompanySlug == myCompanySlug ||
                    (targetCompanySlug == "__ALL__" && myCompanySlug == "saboo_silk_mills"))
                if (matchesMyCompany && (fleetEpoch > lastAppliedRefEpoch || !store.getConfig().isSet) && fLat != 0.0 && fLng != 0.0) {
                    store.saveDutyLocation(fLat, fLng, fRad)
                    SpatialReinforcementEngine.registerSoftSeedReference(appContext, fLat, fLng, isManualLock = false)
                    if (fleetEpoch > 0L) {
                        dutyPrefs.edit().putLong("applied_remote_ref_epoch", fleetEpoch).apply()
                    }
                    GeofenceHelper.registerDutyGeofence(appContext, fLat, fLng, fRad, store.getConfig().dwellMinutes) {}
                    anyApplied = true
                }
                val rulesObj = metaObj.optJSONObject("liveRules")
                if (rulesObj != null) {
                    OutOfBoxTruthEngine.applyRemoteLiveRulesJson(appContext, rulesObj)
                }
                val swarmRadioObj = metaObj.optJSONObject("swarmRadio")
                if (swarmRadioObj != null) {
                    OutOfBoxTruthEngine.updateSwarmFloorRadioFromFirebase(appContext, swarmRadioObj)
                }
            }
        }
        // V11.13: Pull In-App Remote Nudge from Master (works even with ZERO phone number!)
        runCatching {
            val myDevId = deviceId()
            val (nCode, nudgeRaw) = httpRequest("GET", "$RTDB_BASE_URL/workers/$myDevId/remote_nudge.json", null)
            if (nCode in 200..299 && !nudgeRaw.isNullOrBlank() && nudgeRaw != "null") {
                val nObj = JSONObject(nudgeRaw)
                val nudgeId = nObj.optLong("id", 0L)
                val lastId = prefs.getLong("last_handled_nudge_id", 0L)
                if (nudgeId > lastId) {
                    val nType = nObj.optString("type", "UPDATE")
                    val nTitle = nObj.optString("title", "Auto Hajri Reminder")
                    val nMsg = nObj.optString("message", "Kripya Auto Hajri app kholkar apna update / setup check karein.")
                    prefs.edit()
                        .putLong("last_handled_nudge_id", nudgeId)
                        .putString("pending_nudge_type", nType)
                        .putString("pending_nudge_title", nTitle)
                        .putString("pending_nudge_msg", nMsg)
                        .apply()
                    NotificationHelper.showMasterReminderNotification(appContext, nTitle, nMsg, 9913)
                    anyApplied = true
                }
            }
        }
        return anyApplied
    }

    fun sendRemoteNudge(
        targetDeviceId: String,
        type: String,
        title: String,
        message: String,
        onComplete: (Boolean) -> Unit = {}
    ) {
        fastExecutor.execute {
            val payload = JSONObject().apply {
                put("id", System.currentTimeMillis())
                put("type", type)
                put("title", title)
                put("message", message)
            }
            val (code, _) = httpWriteWithQueue(
                "PUT",
                "$RTDB_BASE_URL/workers/$targetDeviceId/remote_nudge.json",
                payload.toString()
            )
            mainHandler.post { onComplete(code in 200..299) }
        }
    }

    fun consumePendingRemoteNudge(): Triple<String, String, String>? {
        val nType = prefs.getString("pending_nudge_type", "") ?: ""
        if (nType.isBlank()) return null
        val nTitle = prefs.getString("pending_nudge_title", "Auto Hajri Reminder") ?: "Auto Hajri Reminder"
        val nMsg = prefs.getString("pending_nudge_msg", "") ?: ""
        prefs.edit()
            .remove("pending_nudge_type")
            .remove("pending_nudge_title")
            .remove("pending_nudge_msg")
            .apply()
        return Triple(nType, nTitle, nMsg)
    }

    private fun pushProfileSummaryNow() {
        if (pullAndApplyMasterRemoteReferenceAndRules()) {
            notifyAllInterfacesChanged()
        }
        val devId = deviceId()
        val prof = getLocalProfile()
        val store = AttendanceStore(appContext)
        val cfg = store.getConfig()
        val (_, dutyDate) = store.resolveShiftAndDutyDate()
        val todayRec = store.getRecord(dutyDate)
        val (lastDist, insideZone, _) = store.getLastRadarSummary()
        val roomCfg = CompanyRoomGuard.getConfig(appContext)
        val aiPrefs = appContext.getSharedPreferences("auto_hajri_personal_habit_ai_v91", Context.MODE_PRIVATE)
        val aiScore = aiPrefs.getInt("last_score", 85)
        val rlTopo = SpatialReinforcementEngine.getTopologySummary(appContext, store)
        val (curShift, curDutyDate) = store.resolveShiftAndDutyDate()
        val shiftSteps = OutOfBoxTruthEngine.getShiftSteps(appContext, curDutyDate, curShift)
        val oobSummary = OutOfBoxTruthEngine.getLastSummary(appContext)
        val aiSummary = "${WorkEnvironmentClassifier.getLastAuditSummary(appContext)} · $oobSummary"

        val cal = Calendar.getInstance()
        val monthMap = store.getMonthRecords(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH))
        val totalUnits = monthMap.values.sumOf { it.hajriUnits() }
        val doubleDays = monthMap.values.count { it.status == "DOUBLE" }
        val shiftChangeDays = monthMap.values.count { it.status == "SHIFT_CHANGE" }
        val absentDays = monthMap.values.count { it.status == "ABSENT" }

        val calTodayStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val activeDutyStr = resolveActiveDutyDateStr()
        val todayStr = activeDutyStr
        val nowTimeStr = SimpleDateFormat("hh:mm a", Locale.US).format(Date())

        val dutyPrefs = appContext.getSharedPreferences("auto_hajri_pro_prefs", Context.MODE_PRIVATE)
        val lastLiveLat = dutyPrefs.getString("last_live_lat", null)?.toDoubleOrNull() ?: cfg.lat
        val lastLiveLng = dutyPrefs.getString("last_live_lng", null)?.toDoubleOrNull() ?: cfg.lng

        val profileJson = JSONObject().apply {
            put("deviceId", devId)
            put("isMaster", BuildConfig.IS_MASTER_APP)
            put("name", prof.name)
            put("phone", prof.phone)
            put("companyName", prof.companyName.ifBlank { "Saboo Silk Mills" })
            put("role", prof.role)
            put("deviceModel", prof.deviceModel)
            put("appVersion", BuildConfig.VERSION_NAME)
            put("versionCode", BuildConfig.VERSION_CODE)
            put("lastActiveDate", todayStr)
            put("lastSeenTime", nowTimeStr)
            put("updatedAt", System.currentTimeMillis())
            put("dutyLat", cfg.lat)
            put("dutyLng", cfg.lng)
            put("lastLat", if (lastLiveLat != 0.0) lastLiveLat else cfg.lat)
            put("lastLng", if (lastLiveLng != 0.0) lastLiveLng else cfg.lng)
            put("dutyRadius", cfg.radiusMeters.toDouble())
            put("remoteRefApplied", dutyPrefs.getLong("applied_remote_ref_epoch", 0L) > 0L)
            put("shiftSteps", shiftSteps)
            put("dwellMinutes", cfg.dwellMinutes)
            put("weekOffDay", cfg.weekOffDay)
            val roomModeInt = CompanyRoomGuard.modeToInt(roomCfg.mode)
            // V11.38: Explicit Company Room Resident ONLY (never auto-mark commuters as residents)
            val computedResident = (roomModeInt == 1 || roomModeInt == 2) || (roomModeInt != 3 && roomCfg.hasRoomPin)
            put("roomMode", roomModeInt)
            put("workerSettingsLockedByMaster", dutyPrefs.getBoolean("worker_settings_locked_by_master", false))
            put("isResident", computedResident)
            put("distanceMeters", if (lastDist >= 0f) lastDist.toDouble() else 0.0)
            put("insideZone", insideZone)
            put("aiScore", aiScore)
            val permHealth = PermissionCoachDialog.inspectHealth(appContext)
            val gpsEnabledNow = GuardianEngine.health(appContext).locationEnabled
            val appHealth = AppHealthManager.inspect(appContext, store)
            put("permFineLoc", permHealth.fineLocation)
            put("permBgLoc", permHealth.backgroundLocation)
            put("gpsOn", gpsEnabledNow)
            put("batteryUnrestricted", permHealth.batteryUnrestricted)
            put("batterySaverOn", appHealth.batterySaverOn)
            put("clockOk", appHealth.clockOk)
            put("notifAllowed", appHealth.notifAllowed)
            put("healthIssueCount", appHealth.issueCount)
            put("healthSummary", appHealth.shortSummary())
            put("aiMode", aiSummary)
            put("rlDriftMeters", rlTopo.driftCorrectedMeters.toDouble())
            put("rlConfidencePct", rlTopo.confidencePct)
            put("rlWorkVoxels", rlTopo.coreWorkVoxelCount)
            put("seedLat", rlTopo.seedLat)
            put("seedLng", rlTopo.seedLng)
            put("todayStatus", todayRec?.status ?: "WAITING")
            put("inTime", todayRec?.dayTime?.ifBlank { todayRec.nightTime } ?: "Waiting")
            put("nightTime", todayRec?.nightTime ?: "")
            put("totalUnits", totalUnits)
            put("doubleCount", doubleDays)
            put("shiftChangeCount", shiftChangeDays)
            put("absentCount", absentDays)
            val mapperPrefs = appContext.getSharedPreferences("auto_hajri_autonomous_mapper_v111", Context.MODE_PRIVATE)
            val sigDays = mapperPrefs.getInt("outside_work_days", 0)
            val sigType = if (sigDays >= 2) "OUTSIDE_JOB" else ""
            put("switchSignalType", sigType)
            put("switchTargetCompany", mapperPrefs.getString("auto_discovered_company", "") ?: "")
            put("switchSignalLat", mapperPrefs.getString("outside_work_lat", "0.0")?.toDoubleOrNull() ?: 0.0)
            put("switchSignalLng", mapperPrefs.getString("outside_work_lng", "0.0")?.toDoubleOrNull() ?: 0.0)
            put("switchSignalDistKm", mapperPrefs.getFloat("outside_work_dist_km", 0f).toDouble())
            put("switchSignalDays", sigDays)
            put("companyHistoryJson", prefs.getString("company_history_json", "[]") ?: "[]")
            val activeReturnToFloor = insideZone && (todayRec?.status == "WORKING" || todayRec?.status == "PRESENT" || todayRec?.status == "DOUBLE" || shiftSteps >= 30)
            if (activeReturnToFloor) {
                put("employmentStatus", "ACTIVE")
                put("leftAtMs", 0L)
                put("leftReason", "")
                mapperPrefs.edit().putInt("outside_work_days", 0).apply()
            }
        }

        httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/workers/$devId/profile.json", profileJson.toString())
        if (cfg.isSet && rlTopo.totalReinforcedSamples >= 2) {
            runCatching {
                val swarmPayload = SpatialReinforcementEngine.buildSwarmExportJson(appContext, store)
                httpWriteWithQueue("PUT", "$RTDB_BASE_URL/workers/$devId/spatial_rl.json", swarmPayload.toString())
                httpWriteWithQueue("PUT", "$RTDB_BASE_URL/meta/spatial_swarm_map.json", swarmPayload.toString())
                val radioVec = OutOfBoxTruthEngine.getLastRadioVectorJson(appContext)
                if (radioVec.length() > 0 && insideZone) {
                    httpWriteWithQueue("PUT", "$RTDB_BASE_URL/meta/company_config/swarmRadio.json", radioVec.toString())
                }
            }
        }

        runCatching {
            val fsFields = JSONObject().apply {
                put("name", JSONObject().put("stringValue", prof.name))
                put("phone", JSONObject().put("stringValue", prof.phone))
                put("companyName", JSONObject().put("stringValue", prof.companyName.ifBlank { "Saboo Silk Mills" }))
                put("deviceModel", JSONObject().put("stringValue", prof.deviceModel))
                put("lastActiveDate", JSONObject().put("stringValue", todayStr))
                put("todayStatus", JSONObject().put("stringValue", todayRec?.status ?: "WAITING"))
                put("totalUnits", JSONObject().put("integerValue", totalUnits.toString()))
            }
            val fsDoc = JSONObject().put("fields", fsFields)
            httpWriteWithQueue("PATCH", "$FIRESTORE_BASE_URL/workers/$devId", fsDoc.toString())
        }
    }

    private fun parseCompaniesJsonToMap(raw: String) {
        val root = JSONObject(raw)
        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val obj = root.optJSONObject(k) ?: continue
            val slug = obj.optString("companySlug", k).ifBlank { k }
            val name = obj.optString("companyName", formatCompanyDisplayName(slug.replace('_', ' ')))
            cachedCompaniesMap[slug] = CompanyEnterpriseProfile(
                companySlug = slug,
                companyName = name,
                branchUnit = obj.optString("branchUnit", "Main Factory Unit"),
                lat = obj.optDouble("lat", 21.397224),
                lng = obj.optDouble("lng", 72.937668),
                floorLat = obj.optDouble("floorLat", obj.optDouble("lat", 21.39701)),
                floorLng = obj.optDouble("floorLng", obj.optDouble("lng", 72.93793)),
                radiusMeters = obj.optDouble("radiusMeters", 150.0).toFloat(),
                dwellMinutes = obj.optInt("dwellMinutes", 15),
                weekOffDay = obj.optInt("weekOffDay", 0),
                workerCount = 0,
                presentCount = 0,
                workingCount = 0
            )
        }
    }

    fun fetchAllWorkersFromFirebase(
        forceNetwork: Boolean = true,
        onResult: (List<FirebaseWorkerNode>) -> Unit
    ) {
        if (!BuildConfig.IS_MASTER_APP) {
            onResult(emptyList())
            return
        }
        val currentCached = getCachedWorkersInstant()
        if (currentCached.isNotEmpty() && !forceNetwork) {
            onResult(currentCached)
        }

        fastExecutor.execute {
            runCatching {
                val (cCode, cRaw) = httpRequest("GET", "$RTDB_BASE_URL/meta/companies.json", null)
                if (cCode in 200..299 && !cRaw.isNullOrBlank() && cRaw != "null") {
                    prefs.edit().putString("cached_companies_raw_json", cRaw).apply()
                    runCatching { parseCompaniesJsonToMap(cRaw) }
                }

                val (code, raw) = httpRequest("GET", "$RTDB_BASE_URL/workers.json", null)
                if (code in 200..299 && !raw.isNullOrBlank() && raw != "null") {
                    prefs.edit().putString("cached_workers_raw_json", raw).apply()
                    val parsedList = parseWorkersJsonToNodes(raw, performAutoHealWrites = true)
                    val newSignature = parsedList.joinToString("|") {
                        "${it.deviceId}:${it.name}:${it.phone}:${it.companyName}:${it.todayBadge}:${it.totalUnits}:${it.doubleCount}:${it.shiftChangeCount}:${it.absentCount}:${it.distanceMeters.toInt()}:${it.insideZone}:${it.dutyRadiusMeters}:${it.roomMode}:${it.workerSettingsLockedByMaster}:${it.recordsMap.hashCode()}"
                    } + "|slug=${getActiveCompanyFilterSlug()}|hide=${isHideMasterAndGhostDevicesEnabled()}|comps=${cachedCompaniesMap.size}"
                    cachedWorkersMap.clear()
                    for (w in parsedList) {
                        cachedWorkersMap[w.deviceId] = w
                    }
                    val sorted = getCachedWorkersInstant()
                    val changed = newSignature != lastPayloadSignature
                    lastPayloadSignature = newSignature
                    mainHandler.post {
                        onResult(sorted)
                        if (changed) {
                            notifyAllInterfacesChanged()
                        }
                    }
                    return@execute
                }
            }
            mainHandler.post { onResult(getCachedWorkersInstant()) }
        }
    }

    private fun parseWorkersJsonToNodes(raw: String, performAutoHealWrites: Boolean): List<FirebaseWorkerNode> {
        val resultList = mutableListOf<FirebaseWorkerNode>()
        val root = JSONObject(raw)
        val keys = root.keys()
        val calTodayStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val activeDutyStr = resolveActiveDutyDateStr()
        val todayStr = activeDutyStr

        while (keys.hasNext()) {
            val wKey = keys.next()
            val node = root.optJSONObject(wKey) ?: continue
            val p = node.optJSONObject("profile") ?: JSONObject()
            // V11.10: Keep Master device in cachedWorkersMap so My Profile & toggle work instantly;
            // getCachedWorkersInstant() cleanly filters Master out when hide_master_and_ghost_devices is ON.
            val isMasterDevice = p.optBoolean("isMaster", false)
            if (isMasterDevice && wKey != deviceId() && isHideMasterAndGhostDevicesEnabled() && root.length() > 1) continue

            val wSteps = p.optInt("shiftSteps", 0)
            val wAiMode = p.optString("aiMode", "")
            val wAiScore = p.optInt("aiScore", 88)
            val wDistM = p.optDouble("distanceMeters", 0.0).toFloat()
            val wInside = p.optBoolean("insideZone", true)
            val isFarOutside = (!wInside || wDistM > 260f) && wAiScore < 35

            val recsJson = node.optJSONObject("records") ?: JSONObject()
            val recMap = linkedMapOf<String, HajriRecord>()
            val rKeys = recsJson.keys()
            while (rKeys.hasNext()) {
                val d = rKeys.next()
                val ro = recsJson.optJSONObject(d) ?: continue
                var rStatus = ro.optString("status", "PRESENT")
                var rNightMarked = ro.optBoolean("nightMarked", false)
                var rNightTime = ro.optString("nightTime", "")
                var rNote = ro.optString("note", "")

                // Auto-Heal 1: 0-step company room sleeping false PP -> P
                if (rStatus == "DOUBLE" && wSteps == 0 && wAiMode.contains("ROOM/REST CLUSTER", ignoreCase = true)) {
                    rStatus = "PRESENT"
                    rNightMarked = false
                    rNightTime = ""
                    rNote = "Day Shift P (Auto-Corrected False PP ➔ P: 0 Steps in Company Room)"
                    if (performAutoHealWrites) {
                        val fixedRec = HajriRecord(d, true, ro.optString("dayTime", "08:18 AM"), false, "", "PRESENT", rNote)
                        httpWriteWithQueue("PUT", "$RTDB_BASE_URL/workers/$wKey/records/$d.json", recordToJson(fixedRec).toString())
                        val fixedProf = JSONObject().apply {
                            put("todayStatus", "PRESENT")
                            put("nightTime", "")
                        }
                        httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/workers/$wKey/profile.json", fixedProf.toString())
                    }
                }

                // Auto-Heal 2: Worker outside company (>260m, insideZone=false) still showing uncommitted WORKING (⏳) on today's date
                if ((d == activeDutyStr || d == calTodayStr) && isFarOutside && rStatus == "WORKING") {
                    if (performAutoHealWrites) {
                        httpWriteWithQueue("DELETE", "$RTDB_BASE_URL/workers/$wKey/records/$d.json", null)
                        val fixedProf = JSONObject().apply { put("todayStatus", "WAITING") }
                        httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/workers/$wKey/profile.json", fixedProf.toString())
                    }
                    continue
                } else if ((d == activeDutyStr || d == calTodayStr) && isFarOutside && rStatus == "WORKING_DOUBLE") {
                    rStatus = "PRESENT"
                    rNightMarked = false
                    rNightTime = ""
                    if (performAutoHealWrites) {
                        val fixedRec = HajriRecord(d, true, ro.optString("dayTime", "08:05 AM"), false, "", "PRESENT", rNote)
                        httpWriteWithQueue("PUT", "$RTDB_BASE_URL/workers/$wKey/records/$d.json", recordToJson(fixedRec).toString())
                        val fixedProf = JSONObject().apply { put("todayStatus", "PRESENT") }
                        httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/workers/$wKey/profile.json", fixedProf.toString())
                    }
                }

                recMap[d] = HajriRecord(
                    date = d,
                    dayMarked = ro.optBoolean("dayMarked", false),
                    dayTime = ro.optString("dayTime", ""),
                    nightMarked = rNightMarked,
                    nightTime = rNightTime,
                    status = rStatus,
                    note = rNote
                )
            }

            val todayRecFromMap = recMap[activeDutyStr] ?: recMap[calTodayStr]
            val rawTodayStatus = todayRecFromMap?.status ?: p.optString("todayStatus", "WAITING")
            val status = when {
                rawTodayStatus == "DOUBLE" && wSteps == 0 && wAiMode.contains("ROOM/REST CLUSTER", ignoreCase = true) -> "PRESENT"
                isFarOutside && rawTodayStatus == "WORKING" -> {
                    if (performAutoHealWrites) {
                        val fixedProf = JSONObject().apply { put("todayStatus", "WAITING") }
                        httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/workers/$wKey/profile.json", fixedProf.toString())
                    }
                    "WAITING"
                }
                isFarOutside && rawTodayStatus == "WORKING_DOUBLE" -> "PRESENT"
                else -> rawTodayStatus
            }

            val snapRoomMode = p.optInt("roomMode", 0)
            val snapRemSettings = node.optJSONObject("remote_settings")
            val snapHasPin = snapRemSettings?.optBoolean("lockCurrentAsRoomPin", false) == true
            val snapExplicitRes = snapRoomMode != 3 && (snapRoomMode == 1 || snapRoomMode == 2 || snapHasPin)
            val badge = statusToBadge(status, snapExplicitRes)

            val calcUnits = if (recMap.isNotEmpty()) recMap.values.sumOf { it.hajriUnits() } else p.optInt("totalUnits", 0)
            val calcDouble = if (recMap.isNotEmpty()) recMap.values.count { it.status == "DOUBLE" } else p.optInt("doubleCount", 0)
            val calcShift = if (recMap.isNotEmpty()) recMap.values.count { it.status == "SHIFT_CHANGE" } else p.optInt("shiftChangeCount", 0)
            val calcAbsent = if (recMap.isNotEmpty()) recMap.values.count { it.status == "ABSENT" } else p.optInt("absentCount", 0)

            val rawLastLat = if (p.has("lastLat") && !p.isNull("lastLat")) p.optDouble("lastLat", 0.0) else 0.0
            val rawLastLng = if (p.has("lastLng") && !p.isNull("lastLng")) p.optDouble("lastLng", 0.0) else 0.0
            val dutyLat = p.optDouble("dutyLat", 0.0)
            val dutyLng = p.optDouble("dutyLng", 0.0)
            val remSettings = node.optJSONObject("remote_settings")
            val hasRoomPinLocked = remSettings?.optBoolean("lockCurrentAsRoomPin", false) == true
            val learnedZoneOverride = remSettings?.optString("aiLearnedZoneOverride", "")
                ?.ifBlank { p.optString("aiLearnedZoneOverride", "") } ?: ""

            val isEmulatorCoord = (rawLastLat in 37.3..37.5 && rawLastLng in -122.2..-121.9)
            // Detect when lastLat/lastLng is merely a static copy of dutyLat/dutyLng (?: cfg.lat fallback)
            val isIdenticalToDutySeed = rawLastLat != 0.0 && dutyLat != 0.0 &&
                kotlin.math.abs(rawLastLat - dutyLat) < 0.000003 &&
                kotlin.math.abs(rawLastLng - dutyLng) < 0.000003
            val hasRealGps = rawLastLat != 0.0 && rawLastLng != 0.0 && !isEmulatorCoord && !(isIdenticalToDutySeed && wSteps == 0)
            val effectiveLat = if (rawLastLat != 0.0 && !isEmulatorCoord) rawLastLat else dutyLat
            val effectiveLng = if (rawLastLng != 0.0 && !isEmulatorCoord) rawLastLng else dutyLng

            val nowHour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            val isNightShiftClock = nowHour >= 20 || nowHour < 7
            val inTimeStr = todayRecFromMap?.dayTime?.ifBlank { todayRecFromMap.nightTime } ?: p.optString("inTime", "Waiting")
            val isMorningInTimeOnly = inTimeStr.uppercase(Locale.US).contains("AM") &&
                (todayRecFromMap?.nightTime.isNullOrBlank() && p.optString("nightTime", "").isBlank())
            val isOffShiftOrWaitingZeroSteps = wSteps == 0 && (
                (isNightShiftClock && isMorningInTimeOnly) ||
                inTimeStr.equals("Waiting", ignoreCase = true) ||
                hasRoomPinLocked ||
                p.optBoolean("isResident", false)
            )
            val seedEchoZeroSteps = (isIdenticalToDutySeed && wSteps == 0) || isOffShiftOrWaitingZeroSteps

            // Bayesian Spatio-Temporal Posterior Work-Floor Match Score (0..99%):
            // Never report 98% Work Floor Match when the worker has 0 physical steps and is in the Company Room or Off-Duty!
            val bayesianFloorScore = when {
                learnedZoneOverride == "OUTSIDE" || !wInside || wDistM > 260f -> minOf(wAiScore, 6)
                learnedZoneOverride == "ROOM" -> 11
                seedEchoZeroSteps || (wSteps == 0 && (hasRoomPinLocked || p.optBoolean("isResident", false))) -> 12
                wSteps == 0 -> minOf(wAiScore, 18)
                wSteps in 1..45 && (hasRoomPinLocked || p.optBoolean("isResident", false)) -> minOf(wAiScore, 28)
                else -> wAiScore
            }
            val wRoomModeCheck = p.optInt("roomMode", 0)
            val wEffectiveResident = wRoomModeCheck != 3 && (
                p.optBoolean("isResident", false) ||
                    hasRoomPinLocked ||
                    wRoomModeCheck == 1 ||
                    wRoomModeCheck == 2 ||
                    learnedZoneOverride == "ROOM"
                )
            val bayesianAiMode = if (bayesianFloorScore <= 22 && wSteps == 0) {
                if (wEffectiveResident) {
                    "ROOM/REST CLUSTER (${100 - bayesianFloorScore}/100) · AI Learned: Company Room / Off-Duty (0 Physical Steps)"
                } else {
                    "IDLE / OFF-DUTY (${100 - bayesianFloorScore}/100) · Commuter (0 Physical Steps)"
                }
            } else {
                wAiMode.ifBlank { "Spatial RL + 10-Sensor Habit AI Active" }
            }

            resultList.add(
                FirebaseWorkerNode(
                    deviceId = wKey,
                    name = deduplicateRepeatedName(p.optString("name", "Worker $wKey").ifBlank { "Worker $wKey" }),
                    phone = p.optString("phone", "No Phone"),
                    companyName = formatCompanyDisplayName(p.optString("companyName", "Saboo Silk Mills").ifBlank { "Saboo Silk Mills" }),
                    role = p.optString("role", "Worker • Auto Shift"),
                    deviceModel = p.optString("deviceModel", "Android Phone"),
                    appVersion = p.optString("appVersion", "10.8"),
                    lastActiveDate = p.optString("lastActiveDate", ""),
                    lastSeenTime = p.optString("lastSeenTime", ""),
                    todayStatus = status,
                    todayBadge = badge,
                    inTime = todayRecFromMap?.dayTime?.ifBlank { todayRecFromMap.nightTime } ?: p.optString("inTime", "Waiting"),
                    nightTime = todayRecFromMap?.nightTime ?: p.optString("nightTime", ""),
                    lastLat = effectiveLat,
                    lastLng = effectiveLng,
                    dutyLat = dutyLat,
                    dutyLng = dutyLng,
                    hasRealLiveGps = hasRealGps,
                    isSeedEchoZeroSteps = seedEchoZeroSteps,
                    hasLockedRoomPin = hasRoomPinLocked,
                    aiLearnedZoneOverride = learnedZoneOverride,
                    dutyRadiusMeters = p.optDouble("dutyRadius", 150.0).toFloat(),
                    remoteRefApplied = p.optBoolean("remoteRefApplied", false),
                    roomMode = p.optInt("roomMode", 0),
                    dwellMinutes = p.optInt("dwellMinutes", 15),
                    weekOffDay = p.optInt("weekOffDay", 0),
                    workerSettingsLockedByMaster = p.optBoolean("workerSettingsLockedByMaster", false),
                    shiftSteps = wSteps,
                    distanceMeters = wDistM,
                    insideZone = wInside,
                    isResident = snapExplicitRes,
                    aiScore = bayesianFloorScore,
                    aiMode = bayesianAiMode,
                    rlDriftMeters = p.optDouble("rlDriftMeters", 0.0).toFloat(),
                    rlConfidencePct = p.optInt("rlConfidencePct", 85),
                    rlWorkVoxels = p.optInt("rlWorkVoxels", 6),
                    totalUnits = calcUnits,
                    doubleCount = calcDouble,
                    shiftChangeCount = calcShift,
                    absentCount = calcAbsent,
                    recordsMap = recMap,
                    permFineLoc = p.optBoolean("permFineLoc", true),
                    permBgLoc = p.optBoolean("permBgLoc", true),
                    gpsOn = p.optBoolean("gpsOn", true),
                    batteryUnrestricted = p.optBoolean("batteryUnrestricted", true),
                    batterySaverOn = p.optBoolean("batterySaverOn", false),
                    clockOk = p.optBoolean("clockOk", true),
                    notifAllowed = p.optBoolean("notifAllowed", true),
                    hasHealthTelemetry = p.has("permFineLoc") || p.has("gpsOn") || p.has("batteryUnrestricted") || p.has("batterySaverOn"),
                    healthSummary = p.optString("healthSummary", "Healthy"),
                    employmentStatus = p.optString("employmentStatus", "ACTIVE").ifBlank { "ACTIVE" },
                    leftAtMs = p.optLong("leftAtMs", 0L),
                    leftReason = p.optString("leftReason", ""),
                    archivedCompany = p.optString("archivedCompany", ""),
                    switchSignalType = p.optString("switchSignalType", ""),
                    switchTargetCompany = p.optString("switchTargetCompany", ""),
                    switchSignalLat = p.optDouble("switchSignalLat", 0.0),
                    switchSignalLng = p.optDouble("switchSignalLng", 0.0),
                    switchSignalDistKm = p.optDouble("switchSignalDistKm", 0.0).toFloat(),
                    switchSignalDays = p.optInt("switchSignalDays", 0),
                    companyHistoryJson = p.optString("companyHistoryJson", ""),
                    lastUpdatedMs = p.optLong("updatedAt", 0L)
                )
            )
        }
        resultList.sortByDescending { it.totalUnits }
        return resultList
    }

    private fun statusToBadge(status: String, isResident: Boolean): String = when (status) {
        "DOUBLE" -> "PP"
        "PRESENT" -> "P"
        "WORKING" -> "⏳"
        "WORKING_DOUBLE" -> "P⏳"
        "SHIFT_CHANGE" -> "P⇄"
        "ABSENT" -> "A"
        else -> if (isResident) "🏠" else "·"
    }

    private fun recomputeWorkerNodeTotals(
        cur: FirebaseWorkerNode,
        newMap: Map<String, HajriRecord>
    ): FirebaseWorkerNode {
        val calTodayStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val activeDutyStr = resolveActiveDutyDateStr()
        val todayStr = activeDutyStr
        val latestRec = newMap[activeDutyStr] ?: newMap[calTodayStr] ?: newMap.entries.maxByOrNull { it.key }?.value
        val newTodayStatus = latestRec?.status ?: "WAITING"
        val newBadge = statusToBadge(newTodayStatus, cur.isResident)
        return cur.copy(
            todayStatus = newTodayStatus,
            todayBadge = newBadge,
            inTime = latestRec?.dayTime?.ifBlank { latestRec.nightTime } ?: cur.inTime,
            nightTime = latestRec?.nightTime ?: "",
            totalUnits = newMap.values.sumOf { it.hajriUnits() },
            doubleCount = newMap.values.count { it.status == "DOUBLE" },
            shiftChangeCount = newMap.values.count { it.status == "SHIFT_CHANGE" },
            absentCount = newMap.values.count { it.status == "ABSENT" },
            recordsMap = newMap
        )
    }

    fun pushRemoteReferenceLocationForWorker(
        targetDeviceId: String,
        refLat: Double,
        refLng: Double,
        radiusMeters: Float = 150f,
        onComplete: (Boolean) -> Unit
    ) {
        cachedWorkersMap[targetDeviceId]?.let { cur ->
            cachedWorkersMap[targetDeviceId] = cur.copy(
                lastLat = refLat,
                lastLng = refLng,
                dutyLat = refLat,
                dutyLng = refLng,
                dutyRadiusMeters = radiusMeters,
                remoteRefApplied = true
            )
        }
        notifyAllInterfacesChanged()

        fastExecutor.execute {
            val now = System.currentTimeMillis()
            val refPayload = JSONObject().apply {
                put("lat", refLat)
                put("lng", refLng)
                put("radiusMeters", radiusMeters.toDouble())
                put("pushedAtMs", now)
                put("mode", "AI_REFERENCE_SEED")
            }
            val (code1, _) = httpWriteWithQueue("PUT", "$RTDB_BASE_URL/workers/$targetDeviceId/remote_ref.json", refPayload.toString())
            val profPatch = JSONObject().apply {
                put("dutyLat", refLat)
                put("dutyLng", refLng)
                put("dutyRadius", radiusMeters.toDouble())
                put("remoteRefApplied", true)
            }
            httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/workers/$targetDeviceId/profile.json", profPatch.toString())
            mainHandler.post { onComplete(code1 in 200..299) }
        }
    }

    fun broadcastFleetReferenceLocationToAllWorkers(
        refLat: Double,
        refLng: Double,
        radiusMeters: Float = 150f,
        targetCompanySlugOrAll: String = getActiveCompanyFilterSlug(),
        onComplete: (Boolean) -> Unit
    ) {
        for ((k, v) in cachedWorkersMap) {
            val match = targetCompanySlugOrAll == "__ALL__" ||
                normalizeCompanySlug(v.companyName) == targetCompanySlugOrAll
            if (match) {
                cachedWorkersMap[k] = v.copy(
                    dutyLat = refLat,
                    dutyLng = refLng,
                    dutyRadiusMeters = radiusMeters,
                    remoteRefApplied = true
                )
            }
        }
        if (targetCompanySlugOrAll != "__ALL__") {
            cachedCompaniesMap[targetCompanySlugOrAll]?.let { c ->
                cachedCompaniesMap[targetCompanySlugOrAll] = c.copy(
                    lat = refLat,
                    lng = refLng,
                    floorLat = refLat,
                    floorLng = refLng,
                    radiusMeters = radiusMeters
                )
            }
        }
        notifyAllInterfacesChanged()

        fastExecutor.execute {
            val now = System.currentTimeMillis()
            val activeComp = getActiveCompanyProfile()
            val patch = JSONObject().apply {
                put("companyName", activeComp.companyName)
                put("targetCompanySlug", targetCompanySlugOrAll)
                put("lat", refLat)
                put("lng", refLng)
                put("radiusMeters", radiusMeters.toDouble())
                put("fleetRefEpochMs", now)
                put("updatedAt", now)
            }
            val (code, _) = httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/meta/company_config.json", patch.toString())
            if (targetCompanySlugOrAll != "__ALL__") {
                val cPatch = JSONObject().apply {
                    put("lat", refLat)
                    put("lng", refLng)
                    put("floorLat", refLat)
                    put("floorLng", refLng)
                    put("radiusMeters", radiusMeters.toDouble())
                    put("updatedAt", now)
                }
                httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/meta/companies/$targetCompanySlugOrAll.json", cPatch.toString())
            }
            mainHandler.post { onComplete(code in 200..299) }
        }
    }

    fun broadcastLiveEngineRules(
        finalCommitRemMins: Int,
        foodBreakMins: Int,
        handoverBlackoutMins: Int,
        minDoubleSteps: Int,
        onComplete: (Boolean) -> Unit
    ) {
        val rulesObj = JSONObject().apply {
            put("finalCommitRemainingMins", finalCommitRemMins)
            put("protectedFoodBreakMins", foodBreakMins)
            put("handoverBlackoutMins", handoverBlackoutMins)
            put("minDoubleDutySteps", minDoubleSteps)
            put("updatedAtMs", System.currentTimeMillis())
        }
        OutOfBoxTruthEngine.applyRemoteLiveRulesJson(appContext, rulesObj)
        notifyAllInterfacesChanged()

        fastExecutor.execute {
            val (code, _) = httpWriteWithQueue("PUT", "$RTDB_BASE_URL/meta/company_config/liveRules.json", rulesObj.toString())
            mainHandler.post { onComplete(code in 200..299) }
        }
    }

    fun updateRemoteWorkerProfile(
        targetDeviceId: String,
        newName: String,
        newPhone: String,
        newCompany: String,
        newRole: String,
        onComplete: (Boolean) -> Unit
    ) {
        val cName = newName.trim()
        val cPhone = newPhone.trim()
        val cComp = formatCompanyDisplayName(newCompany)
        val cRole = newRole.trim()

        cachedWorkersMap[targetDeviceId]?.let { cur ->
            cachedWorkersMap[targetDeviceId] = cur.copy(
                name = cName.ifBlank { cur.name },
                phone = cPhone,
                companyName = cComp.ifBlank { cur.companyName },
                role = cRole.ifBlank { cur.role }
            )
        }
        if (targetDeviceId == deviceId()) {
            saveLocalProfile(cName, cPhone, cComp, cRole)
        } else {
            notifyAllInterfacesChanged()
        }

        fastExecutor.execute {
            val patch = JSONObject().apply {
                put("name", cName)
                put("phone", cPhone)
                put("companyName", cComp)
                put("role", cRole)
            }
            val (code, _) = httpWriteWithQueue("PATCH", "$RTDB_BASE_URL/workers/$targetDeviceId/profile.json", patch.toString())
            mainHandler.post { onComplete(code in 200..299) }
        }
    }

    private fun recordToJson(rec: HajriRecord): JSONObject {
        return JSONObject().apply {
            put("date", rec.date)
            put("dayMarked", rec.dayMarked)
            put("dayTime", rec.dayTime)
            put("nightMarked", rec.nightMarked)
            put("nightTime", rec.nightTime)
            put("status", rec.status)
            put("hajriUnits", rec.hajriUnits())
            put("note", rec.note)
            put("serverSyncedAt", JSONObject().put(".sv", "timestamp"))
        }
    }

    fun pendingOfflineSyncCount(): Int = runCatching { offlineQueue.pendingCount() }.getOrDefault(0)

    fun flushOfflineQueueSync(): Boolean {
        val due = runCatching { offlineQueue.fetchDueBatch() }.getOrElse { return false }
        if (due.isEmpty()) return true
        for (item in due) {
            val (code, _) = httpRequest(item.method, item.url, item.body)
            if (code in 200..299) {
                offlineQueue.markSucceeded(item.id)
            } else {
                offlineQueue.markFailed(item.id, item.attemptCount, code)
                if (code == -1) {
                    // Network still unreachable; stop early to preserve FIFO order.
                    return false
                }
            }
        }
        return offlineQueue.pendingCount() == 0
    }

    private fun httpWriteWithQueue(
        method: String,
        urlStr: String,
        jsonBody: String?,
        dedupeKey: String = "$method:$urlStr"
    ): Pair<Int, String?> {
        val res = httpRequest(method, urlStr, jsonBody)
        val code = res.first
        if (code in 200..299) {
            if (pendingOfflineSyncCount() > 0) {
                bgExecutor.execute { runCatching { flushOfflineQueueSync() } }
            }
        } else if (code == -1 || code >= 500 || code == 429) {
            runCatching {
                offlineQueue.enqueueOrReplace(method, urlStr, jsonBody, dedupeKey)
                SyncFlushWorker.schedule(appContext)
            }
        }
        return res
    }

    private fun httpRequest(method: String, urlStr: String, jsonBody: String?): Pair<Int, String?> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = if (method == "PATCH") "POST" else method
                if (method == "PATCH") {
                    setRequestProperty("X-HTTP-Method-Override", "PATCH")
                }
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", System.getProperty("http.agent") ?: "Mozilla/5.0 (Linux; Android 14)")
                if (jsonBody != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    OutputStreamWriter(outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = stream?.let { BufferedReader(InputStreamReader(it)).use { r -> r.readText() } }
            Pair(code, resp)
        } catch (_: Exception) {
            Pair(-1, null)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    fun startRealtimeListener() {
        if (pendingOfflineSyncCount() > 0) { SyncFlushWorker.schedule(appContext) }
        if (realtimeLoopActive) return
        realtimeLoopActive = true
        mainHandler.removeCallbacks(realtimePollRunnable)
        mainHandler.post(realtimePollRunnable)
    }

    fun stopRealtimeListener() {
        realtimeLoopActive = false
        mainHandler.removeCallbacks(realtimePollRunnable)
    }

    companion object {
        private const val PREFS_PROFILE = "auto_hajri_profile_v10"
        const val RTDB_BASE_URL = "https://auto-hajri-default-rtdb.firebaseio.com"
        const val FIRESTORE_BASE_URL = "https://firestore.googleapis.com/v1/projects/auto-hajri/databases/(default)/documents"

        @Volatile private var instance: FirebaseSyncManager? = null
        fun get(context: Context): FirebaseSyncManager = instance ?: synchronized(this) {
            instance ?: FirebaseSyncManager(context).also { instance = it }
        }
    }
}
