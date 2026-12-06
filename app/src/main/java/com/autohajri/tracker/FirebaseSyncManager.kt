package com.autohajri.tracker

import android.annotation.SuppressLint
import android.content.Context
import android.location.Geocoder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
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
    val recordsMap: Map<String, HajriRecord>
)

class FirebaseSyncManager private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_PROFILE, Context.MODE_PRIVATE)
    // Separate fast 4-thread pool for user edits/fetches vs single-thread background telemetry
    private val fastExecutor = Executors.newFixedThreadPool(4)
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val cachedWorkersMap = ConcurrentHashMap<String, FirebaseWorkerNode>()
    private val uiListeners = CopyOnWriteArraySet<() -> Unit>()
    @Volatile private var lastPayloadSignature: String = ""
    @Volatile private var realtimeLoopActive: Boolean = false

    private val realtimePollRunnable = object : Runnable {
        override fun run() {
            if (!realtimeLoopActive) return
            fetchAllWorkersFromFirebase(forceNetwork = true) { _ ->
                // fetchAllWorkersFromFirebase automatically notifies listeners when data changes
            }
            if (!BuildConfig.IS_MASTER_APP) {
                fastExecutor.execute {
                    val changed = pullAndApplyMasterRemoteReferenceAndRules()
                    if (changed) {
                        mainHandler.post { notifyAllInterfacesChanged() }
                    }
                }
            }
            if (realtimeLoopActive) {
                mainHandler.postDelayed(this, 6000L)
            }
        }
    }

    init {
        // Warm in-memory cache from last saved JSON snapshot so Master tabs render in 0ms on launch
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

    fun getCachedWorkersInstant(): List<FirebaseWorkerNode> {
        return cachedWorkersMap.values.sortedByDescending { it.totalUnits }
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
        val cleanCompany = companyName.trim().ifBlank { "Auto Hajri Plant" }
        prefs.edit()
            .putString("worker_name_enc", runCatching { EmployeeProfileVault.encrypt(appContext, cleanName) }.getOrDefault(""))
            .putString("worker_phone_enc", runCatching { EmployeeProfileVault.encrypt(appContext, cleanPhone) }.getOrDefault(""))
            .putString("worker_name_plain", cleanName)
            .putString("worker_phone_plain", cleanPhone)
            .putString("company_name", cleanCompany)
            .putString("worker_role", role)
            .putBoolean("profile_registered_v10", true)
            .commit()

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
        val devName = runCatching {
            Settings.Global.getString(appContext.contentResolver, "device_name")
        }.getOrNull().orEmpty()
        val btName = runCatching {
            Settings.Secure.getString(appContext.contentResolver, "bluetooth_name")
        }.getOrNull().orEmpty()
        val candidate = devName.ifBlank { btName }.trim()
        return if (candidate.isNotBlank() && !candidate.equals(Build.MODEL, ignoreCase = true)) {
            candidate
        } else {
            "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
        }
    }

    fun autoFetchCompanyAndAreaName(onResult: (String, Double?, Double?) -> Unit) {
        fastExecutor.execute {
            var company = prefs.getString("company_name", "") ?: ""
            var masterLat: Double? = null
            var masterLng: Double? = null

            val (_, metaRaw) = httpRequest("GET", "$RTDB_BASE_URL/meta/company_config.json", null)
            if (!metaRaw.isNullOrBlank() && metaRaw != "null") {
                runCatching {
                    val obj = JSONObject(metaRaw)
                    val remoteCompany = obj.optString("companyName", "")
                    if (remoteCompany.isNotBlank() && company.isBlank()) {
                        company = remoteCompany
                    }
                    val rLat = obj.optDouble("lat", 0.0)
                    val rLng = obj.optDouble("lng", 0.0)
                    if (rLat != 0.0 && rLng != 0.0) {
                        masterLat = rLat
                        masterLng = rLng
                    }
                }
            }

            if (company.isBlank()) {
                val store = AttendanceStore(appContext)
                val cfg = store.getConfig()
                if (cfg.isSet) {
                    runCatching {
                        @Suppress("DEPRECATION")
                        val list = Geocoder(appContext, Locale.getDefault()).getFromLocation(cfg.lat, cfg.lng, 1)
                        if (!list.isNullOrEmpty()) {
                            val addr = list[0]
                            val area = addr.subLocality ?: addr.thoroughfare ?: addr.locality ?: ""
                            if (area.isNotBlank()) {
                                company = "$area Industrial Unit"
                            }
                        }
                    }
                }
            }

            val (_, swarmRaw) = httpRequest("GET", "$RTDB_BASE_URL/meta/spatial_swarm_map.json", null)
            if (!swarmRaw.isNullOrBlank() && swarmRaw != "null") {
                runCatching {
                    val swarmObj = JSONObject(swarmRaw)
                    val store = AttendanceStore(appContext)
                    SpatialReinforcementEngine.mergeSwarmConsensusFromFirebase(appContext, store, swarmObj)
                    val sLat = swarmObj.optDouble("convergedLat", 0.0)
                    val sLng = swarmObj.optDouble("convergedLng", 0.0)
                    if (sLat != 0.0 && sLng != 0.0) {
                        masterLat = sLat
                        masterLng = sLng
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
        fastExecutor.execute {
            runCatching {
                val store = AttendanceStore(appContext)
                val cfg = store.getConfig()
                val payload = JSONObject().apply {
                    put("companyName", companyName.ifBlank { "Auto Hajri Plant" })
                    put("lat", cfg.lat)
                    put("lng", cfg.lng)
                    put("radiusMeters", cfg.radiusMeters.toDouble())
                    put("dwellMinutes", cfg.dwellMinutes)
                    put("weekOffDay", cfg.weekOffDay)
                    put("updatedAt", System.currentTimeMillis())
                }
                httpRequest("PATCH", "$RTDB_BASE_URL/meta/company_config.json", payload.toString())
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
                                .putInt("week_off", prof.optInt("weekOffDay", Calendar.SUNDAY))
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
                httpRequest("DELETE", "$RTDB_BASE_URL/workers/$myId/records/$dateStr.json", null)
                pushProfileSummaryNow()
            }
        }
    }

    /**
     * Master Control: Remotely edits or clears any date (1..31) on a worker's 3x11 Hajri calendar!
     * Updates cachedWorkersMap in 0 milliseconds so every tab & calendar updates immediately!
     */
    fun overrideRemoteWorkerDateRecord(
        targetDeviceId: String,
        dateStr: String,
        newStatus: String, // "PRESENT_DAY", "PRESENT_NIGHT", "DOUBLE", "SHIFT_CHANGE", "ABSENT", "CLEAR"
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

        // 1. Instant 0-ms Optimistic In-Memory & Local SQLite Update across ALL interfaces!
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

        // 2. Fast-Lane Firebase Sync in background
        fastExecutor.execute {
            val now = System.currentTimeMillis()
            if (updatedRec == null) {
                httpRequest("DELETE", "$RTDB_BASE_URL/workers/$targetDeviceId/records/$dateStr.json", null)
                val ov = JSONObject().apply {
                    put("action", "CLEAR")
                    put("overrideAtMs", now)
                }
                val (c, _) = httpRequest("PUT", "$RTDB_BASE_URL/workers/$targetDeviceId/record_overrides/$dateStr.json", ov.toString())
                mainHandler.post { onComplete(c in 200..299) }
                return@execute
            }

            val recJson = recordToJson(updatedRec)
            val (code1, _) = httpRequest("PUT", "$RTDB_BASE_URL/workers/$targetDeviceId/records/$dateStr.json", recJson.toString())

            val ovJson = JSONObject(recJson.toString()).apply {
                put("action", "SET")
                put("overrideAtMs", now)
            }
            httpRequest("PUT", "$RTDB_BASE_URL/workers/$targetDeviceId/record_overrides/$dateStr.json", ovJson.toString())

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
            httpRequest("PATCH", "$RTDB_BASE_URL/workers/$targetDeviceId/profile.json", profPatch.toString())
            mainHandler.post { onComplete(code1 in 200..299) }
        }
    }

    /**
     * Master Control: Remotely configures a worker's Room Resident Mode, Sleeping Room Pin,
     * Geofence Radius, Dwell Minutes, Weekly Off Day, and Freeze-Worker-Settings lock!
     */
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
        // 1. Instant 0-ms Optimistic In-Memory Update
        cachedWorkersMap[targetDeviceId]?.let { cur ->
            cachedWorkersMap[targetDeviceId] = cur.copy(
                roomMode = roomMode,
                isResident = roomMode != 3 || lockCurrentSpotAsRoomPin,
                dutyRadiusMeters = radiusMeters,
                dwellMinutes = dwellMinutes,
                weekOffDay = weekOffDay,
                workerSettingsLockedByMaster = freezeWorkerEdit
            )
        }
        notifyAllInterfacesChanged()

        // 2. Fast-Lane Firebase Push
        fastExecutor.execute {
            val now = System.currentTimeMillis()
            val payload = JSONObject().apply {
                put("roomMode", roomMode)
                put("lockCurrentAsRoomPin", lockCurrentSpotAsRoomPin)
                put("roomPinLat", workerLiveLat)
                put("roomPinLng", workerLiveLng)
                put("radiusMeters", radiusMeters.toDouble())
                put("dwellMinutes", dwellMinutes)
                put("weekOffDay", weekOffDay)
                put("freezeWorkerEdit", freezeWorkerEdit)
                put("pushedAtMs", now)
            }
            val (code, _) = httpRequest("PUT", "$RTDB_BASE_URL/workers/$targetDeviceId/remote_settings.json", payload.toString())
            val profPatch = JSONObject().apply {
                put("roomMode", roomMode)
                put("isResident", roomMode != 3 || lockCurrentSpotAsRoomPin)
                put("dutyRadius", radiusMeters.toDouble())
                put("dwellMinutes", dwellMinutes)
                put("weekOffDay", weekOffDay)
                put("workerSettingsLockedByMaster", freezeWorkerEdit)
            }
            httpRequest("PATCH", "$RTDB_BASE_URL/workers/$targetDeviceId/profile.json", profPatch.toString())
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
                httpRequest("PUT", "$RTDB_BASE_URL/workers/$myId/records/${record.date}.json", recJson.toString())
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
                    httpRequest("PATCH", "$RTDB_BASE_URL/workers/$devId/records.json", mapJson.toString())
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
                if (refEpoch > lastAppliedRefEpoch && rLat != 0.0 && rLng != 0.0) {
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
                if ((fleetEpoch > lastAppliedRefEpoch || !store.getConfig().isSet) && fLat != 0.0 && fLng != 0.0) {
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
        return anyApplied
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

        val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val nowTimeStr = SimpleDateFormat("hh:mm a", Locale.US).format(Date())

        val dutyPrefs = appContext.getSharedPreferences("auto_hajri_pro_prefs", Context.MODE_PRIVATE)
        val lastLiveLat = dutyPrefs.getString("last_live_lat", null)?.toDoubleOrNull() ?: cfg.lat
        val lastLiveLng = dutyPrefs.getString("last_live_lng", null)?.toDoubleOrNull() ?: cfg.lng

        val profileJson = JSONObject().apply {
            put("deviceId", devId)
            put("isMaster", BuildConfig.IS_MASTER_APP)
            put("name", prof.name)
            put("phone", prof.phone)
            put("companyName", prof.companyName.ifBlank { "Auto Hajri Plant" })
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
            put("roomMode", CompanyRoomGuard.modeToInt(roomCfg.mode))
            put("workerSettingsLockedByMaster", dutyPrefs.getBoolean("worker_settings_locked_by_master", false))
            put("isResident", roomCfg.hasRoomPin || WorkEnvironmentClassifier.isAutoDetectedCompanyResident(appContext))
            put("distanceMeters", if (lastDist >= 0f) lastDist.toDouble() else 0.0)
            put("insideZone", insideZone)
            put("aiScore", aiScore)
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
        }

        httpRequest("PUT", "$RTDB_BASE_URL/workers/$devId/profile.json", profileJson.toString())
        if (cfg.isSet && rlTopo.totalReinforcedSamples >= 2) {
            runCatching {
                val swarmPayload = SpatialReinforcementEngine.buildSwarmExportJson(appContext, store)
                httpRequest("PUT", "$RTDB_BASE_URL/workers/$devId/spatial_rl.json", swarmPayload.toString())
                httpRequest("PUT", "$RTDB_BASE_URL/meta/spatial_swarm_map.json", swarmPayload.toString())
                val radioVec = OutOfBoxTruthEngine.getLastRadioVectorJson(appContext)
                if (radioVec.length() > 0 && insideZone) {
                    httpRequest("PUT", "$RTDB_BASE_URL/meta/company_config/swarmRadio.json", radioVec.toString())
                }
            }
        }

        runCatching {
            val fsFields = JSONObject().apply {
                put("name", JSONObject().put("stringValue", prof.name))
                put("phone", JSONObject().put("stringValue", prof.phone))
                put("companyName", JSONObject().put("stringValue", prof.companyName.ifBlank { "Auto Hajri Plant" }))
                put("deviceModel", JSONObject().put("stringValue", prof.deviceModel))
                put("lastActiveDate", JSONObject().put("stringValue", todayStr))
                put("todayStatus", JSONObject().put("stringValue", todayRec?.status ?: "WAITING"))
                put("totalUnits", JSONObject().put("integerValue", totalUnits.toString()))
            }
            val fsDoc = JSONObject().put("fields", fsFields)
            httpRequest("PATCH", "$FIRESTORE_BASE_URL/workers/$devId", fsDoc.toString())
        }
    }

    fun fetchAllWorkersFromFirebase(
        forceNetwork: Boolean = true,
        onResult: (List<FirebaseWorkerNode>) -> Unit
    ) {
        // Immediate 0ms cached delivery if we already have cached nodes and caller doesn't force wait
        val currentCached = getCachedWorkersInstant()
        if (currentCached.isNotEmpty() && !forceNetwork) {
            onResult(currentCached)
        }

        fastExecutor.execute {
            runCatching {
                val (code, raw) = httpRequest("GET", "$RTDB_BASE_URL/workers.json", null)
                if (code in 200..299 && !raw.isNullOrBlank() && raw != "null") {
                    prefs.edit().putString("cached_workers_raw_json", raw).apply()
                    val parsedList = parseWorkersJsonToNodes(raw, performAutoHealWrites = true)
                    val newSignature = parsedList.joinToString("|") {
                        "${it.deviceId}:${it.name}:${it.phone}:${it.companyName}:${it.todayBadge}:${it.totalUnits}:${it.doubleCount}:${it.shiftChangeCount}:${it.absentCount}:${it.dutyRadiusMeters}:${it.roomMode}:${it.workerSettingsLockedByMaster}:${it.recordsMap.hashCode()}"
                    }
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
        while (keys.hasNext()) {
            val wKey = keys.next()
            val node = root.optJSONObject(wKey) ?: continue
            val p = node.optJSONObject("profile") ?: JSONObject()
            val isMasterDevice = p.optBoolean("isMaster", false)
            if (isMasterDevice && root.length() > 1) continue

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

                val wSteps = p.optInt("shiftSteps", 0)
                val wAiMode = p.optString("aiMode", "")
                if (rStatus == "DOUBLE" && wSteps == 0 && wAiMode.contains("ROOM/REST CLUSTER", ignoreCase = true)) {
                    rStatus = "PRESENT"
                    rNightMarked = false
                    rNightTime = ""
                    rNote = "Day Shift P (Auto-Corrected False PP ➔ P: 0 Steps in Company Room)"
                    if (performAutoHealWrites) {
                        val fixedRec = HajriRecord(d, true, ro.optString("dayTime", "08:18 AM"), false, "", "PRESENT", rNote)
                        httpRequest("PUT", "$RTDB_BASE_URL/workers/$wKey/records/$d.json", recordToJson(fixedRec).toString())
                        val fixedProf = JSONObject().apply {
                            put("todayStatus", "PRESENT")
                            put("nightTime", "")
                        }
                        httpRequest("PATCH", "$RTDB_BASE_URL/workers/$wKey/profile.json", fixedProf.toString())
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

            val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            val todayRecFromMap = recMap[todayStr]
            val rawTodayStatus = todayRecFromMap?.status ?: p.optString("todayStatus", "WAITING")
            val status = if (rawTodayStatus == "DOUBLE" && p.optInt("shiftSteps", 0) == 0 && p.optString("aiMode", "").contains("ROOM/REST CLUSTER", ignoreCase = true)) {
                "PRESENT"
            } else rawTodayStatus

            val badge = statusToBadge(status, p.optBoolean("isResident", false))

            val calcUnits = if (recMap.isNotEmpty()) recMap.values.sumOf { it.hajriUnits() } else p.optInt("totalUnits", 0)
            val calcDouble = if (recMap.isNotEmpty()) recMap.values.count { it.status == "DOUBLE" } else p.optInt("doubleCount", 0)
            val calcShift = if (recMap.isNotEmpty()) recMap.values.count { it.status == "SHIFT_CHANGE" } else p.optInt("shiftChangeCount", 0)
            val calcAbsent = if (recMap.isNotEmpty()) recMap.values.count { it.status == "ABSENT" } else p.optInt("absentCount", 0)

            resultList.add(
                FirebaseWorkerNode(
                    deviceId = wKey,
                    name = p.optString("name", "Worker $wKey").ifBlank { "Worker $wKey" },
                    phone = p.optString("phone", "No Phone"),
                    companyName = p.optString("companyName", "Auto Hajri Plant"),
                    role = p.optString("role", "Worker • Auto Shift"),
                    deviceModel = p.optString("deviceModel", "Android Phone"),
                    appVersion = p.optString("appVersion", "10.6"),
                    lastActiveDate = p.optString("lastActiveDate", ""),
                    lastSeenTime = p.optString("lastSeenTime", ""),
                    todayStatus = status,
                    todayBadge = badge,
                    inTime = todayRecFromMap?.dayTime?.ifBlank { todayRecFromMap.nightTime } ?: p.optString("inTime", "Waiting"),
                    nightTime = todayRecFromMap?.nightTime ?: p.optString("nightTime", ""),
                    lastLat = p.optDouble("lastLat", p.optDouble("dutyLat", 0.0)),
                    lastLng = p.optDouble("lastLng", p.optDouble("dutyLng", 0.0)),
                    dutyRadiusMeters = p.optDouble("dutyRadius", 150.0).toFloat(),
                    remoteRefApplied = p.optBoolean("remoteRefApplied", false),
                    roomMode = p.optInt("roomMode", 0),
                    dwellMinutes = p.optInt("dwellMinutes", 15),
                    weekOffDay = p.optInt("weekOffDay", Calendar.SUNDAY),
                    workerSettingsLockedByMaster = p.optBoolean("workerSettingsLockedByMaster", false),
                    shiftSteps = p.optInt("shiftSteps", 0),
                    distanceMeters = p.optDouble("distanceMeters", 0.0).toFloat(),
                    insideZone = p.optBoolean("insideZone", true),
                    isResident = p.optBoolean("isResident", false),
                    aiScore = p.optInt("aiScore", 88),
                    aiMode = p.optString("aiMode", "Spatial RL + 10-Sensor Habit AI Active"),
                    rlDriftMeters = p.optDouble("rlDriftMeters", 0.0).toFloat(),
                    rlConfidencePct = p.optInt("rlConfidencePct", 85),
                    rlWorkVoxels = p.optInt("rlWorkVoxels", 6),
                    totalUnits = calcUnits,
                    doubleCount = calcDouble,
                    shiftChangeCount = calcShift,
                    absentCount = calcAbsent,
                    recordsMap = recMap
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
        "SHIFT_CHANGE" -> "⇄"
        "ABSENT" -> "A"
        else -> if (isResident) "🏠" else "·"
    }

    private fun recomputeWorkerNodeTotals(
        cur: FirebaseWorkerNode,
        newMap: Map<String, HajriRecord>
    ): FirebaseWorkerNode {
        val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val latestRec = newMap[todayStr] ?: newMap.entries.maxByOrNull { it.key }?.value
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
        // 1. Instant 0-ms In-Memory Update
        cachedWorkersMap[targetDeviceId]?.let { cur ->
            cachedWorkersMap[targetDeviceId] = cur.copy(
                lastLat = refLat,
                lastLng = refLng,
                dutyRadiusMeters = radiusMeters,
                remoteRefApplied = true
            )
        }
        notifyAllInterfacesChanged()

        // 2. Fast-Lane Firebase Push
        fastExecutor.execute {
            val now = System.currentTimeMillis()
            val refPayload = JSONObject().apply {
                put("lat", refLat)
                put("lng", refLng)
                put("radiusMeters", radiusMeters.toDouble())
                put("pushedAtMs", now)
                put("mode", "AI_REFERENCE_SEED")
            }
            val (code1, _) = httpRequest("PUT", "$RTDB_BASE_URL/workers/$targetDeviceId/remote_ref.json", refPayload.toString())
            val profPatch = JSONObject().apply {
                put("dutyLat", refLat)
                put("dutyLng", refLng)
                put("dutyRadius", radiusMeters.toDouble())
                put("remoteRefApplied", true)
            }
            httpRequest("PATCH", "$RTDB_BASE_URL/workers/$targetDeviceId/profile.json", profPatch.toString())
            mainHandler.post { onComplete(code1 in 200..299) }
        }
    }

    fun broadcastFleetReferenceLocationToAllWorkers(
        refLat: Double,
        refLng: Double,
        radiusMeters: Float = 150f,
        onComplete: (Boolean) -> Unit
    ) {
        for ((k, v) in cachedWorkersMap) {
            cachedWorkersMap[k] = v.copy(dutyRadiusMeters = radiusMeters, remoteRefApplied = true)
        }
        notifyAllInterfacesChanged()

        fastExecutor.execute {
            val now = System.currentTimeMillis()
            val prof = getLocalProfile()
            val patch = JSONObject().apply {
                put("companyName", prof.companyName.ifBlank { "Auto Hajri Plant" })
                put("lat", refLat)
                put("lng", refLng)
                put("radiusMeters", radiusMeters.toDouble())
                put("fleetRefEpochMs", now)
                put("updatedAt", now)
            }
            val (code, _) = httpRequest("PATCH", "$RTDB_BASE_URL/meta/company_config.json", patch.toString())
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
            val (code, _) = httpRequest("PUT", "$RTDB_BASE_URL/meta/company_config/liveRules.json", rulesObj.toString())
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
        val cComp = newCompany.trim()
        val cRole = newRole.trim()

        // 1. Instant 0-ms In-Memory Update across all screens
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

        // 2. Fast-Lane Firebase Push
        fastExecutor.execute {
            val patch = JSONObject().apply {
                put("name", cName)
                put("phone", cPhone)
                put("companyName", cComp)
                put("role", cRole)
            }
            val (code, _) = httpRequest("PATCH", "$RTDB_BASE_URL/workers/$targetDeviceId/profile.json", patch.toString())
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
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "AutoHajriPro-V10.6-FastSync")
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
