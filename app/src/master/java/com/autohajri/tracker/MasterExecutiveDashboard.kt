package com.autohajri.tracker

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class MasterExecutiveDashboard(
    private val activity: AppCompatActivity,
    private val store: AttendanceStore,
    private val onSwitchToCalendarPopup: () -> Unit,
    private val onOpenGeofenceRules: () -> Unit,
    private val onLockGps: () -> Unit,
    private val onSetLatLng: () -> Unit,
    private val onOpenRoomGuard: () -> Unit,
    private val onRunHabitAiDiag: () -> Unit,
    private val onCheckOtaUpdate: () -> Unit
) : MasterDashboardHost {

    private var activeTab: String = "HOME"
    private var lastRenderedSnapshotKey: String = ""
    private var workerFilter: String = "ALL"
    private var mapViewMode: String = "SATELLITE" // "SATELLITE", "STREET", "RADAR"
    private var mapZoneFilter: String = "ALL" // "ALL", "FLOOR", "WORKING", "ROOM", "OUTSIDE"
    private var previousTabBeforeProfile: String = "WORKERS"
    private var workerSearchQuery: String = ""
    private var profileViewYear: Int = Calendar.getInstance().get(Calendar.YEAR)
    private var profileViewMonth: Int = Calendar.getInstance().get(Calendar.MONTH)
    private var cachedSatMap: LiveSatelliteMapView? = null
    private var cachedSatMapCenterKey: String = ""
    private var isWorkerEditUnlocked: Boolean = false
    private var workersList: List<FirebaseWorkerNode> = emptyList()
    private var selectedWorker: FirebaseWorkerNode? = null
    private var installStats: MasterInstallStats = InstallTelemetryManager.getCachedStats(activity)

    private lateinit var rootLayout: LinearLayout
    private lateinit var viewportScroll: ScrollView
    private lateinit var viewportHost: LinearLayout
    private lateinit var bottomNavRow: LinearLayout

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

    private data class WorkerRadarProjection(
        val worker: FirebaseWorkerNode,
        val effectiveDistM: Float,
        val bearingRad: Double, // 0 = North, PI/2 = East, PI = South, 3*PI/2 = West
        val compassDir: String,
        val zoneCategory: String, // "FLOOR", "WORKING", "IDLE_FLOOR", "ROOM", "OUTSIDE"
        val cleanBadge: String,
        val zoneHeadline: String,
        val zoneShortTag: String,
        val zoneColorHex: String,
        val calibrationLine: String
    )

    override fun buildRootView(): View {
        rootLayout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#F4F6FB"))
        }

        viewportScroll = ScrollView(activity).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        viewportHost = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        viewportScroll.addView(viewportHost)

        bottomNavRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.WHITE)
            setPadding(dp(6), dp(6), dp(6), dp(8))
            elevation = dp(10).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        rootLayout.addView(viewportScroll)
        rootLayout.addView(bottomNavRow)

        val instantList = FirebaseSyncManager.get(activity).getCachedWorkersInstant()
        workersList = if (instantList.isNotEmpty()) instantList else listOf(buildSelfFallbackWorkerNode())
        selectedWorker = workersList.firstOrNull()

        // Reactive sync is driven cleanly via MainActivity.uiSyncCallback -> syncInMemoryWorkersAndRender()

        renderCurrentTab()
        refreshFirebaseData()
        return rootLayout
    }

    override fun syncInMemoryWorkersAndRender() {
        val viewingSelf = selectedWorker != null && isSelfNode(selectedWorker!!)
        val instant = FirebaseSyncManager.get(activity).getCachedWorkersInstant()
        if (instant.isNotEmpty()) {
            workersList = instant
            selectedWorker = when {
                viewingSelf -> buildSelfFallbackWorkerNode()
                selectedWorker == null -> workersList.firstOrNull()
                else -> workersList.find { it.deviceId == selectedWorker?.deviceId } ?: workersList.firstOrNull()
            }
        } else {
            val allUnfiltered = FirebaseSyncManager.get(activity).getCachedWorkersInstant(applyCompanyFilter = false)
            workersList = if (allUnfiltered.isNotEmpty()) emptyList() else listOf(buildSelfFallbackWorkerNode())
            selectedWorker = if (viewingSelf) buildSelfFallbackWorkerNode() else workersList.firstOrNull()
        }
        val snapKey = "$activeTab|${selectedWorker?.deviceId}|${workersList.size}|" +
            workersList.joinToString(";") { w -> "${w.deviceId}:${w.todayStatus}:${w.distanceMeters.toInt()}:${w.totalUnits}:${w.shiftSteps}" }
        if (snapKey != lastRenderedSnapshotKey) {
            lastRenderedSnapshotKey = snapKey
            renderCurrentTab(preserveScroll = true)
        }
    }

    private var selfieRulesSnapshot = MachineSelfieManager.SelfieRulesSnapshot()
    private var todaySelfiePresence: Map<String, Pair<Boolean, Boolean>> = emptyMap()

    fun refreshFirebaseData(showToast: Boolean = false) {
        MachineSelfieManager.fetchAllSelfieRulesMap(activity) { snap ->
            selfieRulesSnapshot = snap
            renderCurrentTab(preserveScroll = true)
        }
        val todaySelfieDate = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        MachineSelfieManager.fetchTodaySelfiePresenceMap(todaySelfieDate) { map ->
            todaySelfiePresence = map
            renderCurrentTab(preserveScroll = true)
        }
        installStats = InstallTelemetryManager.getCachedStats(activity)
        InstallTelemetryManager.fetchMasterInstallStats(activity) { freshStats ->
            installStats = freshStats
            renderCurrentTab()
        }
        FirebaseSyncManager.get(activity).fetchAllWorkersFromFirebase { list ->
            val allUnfiltered = FirebaseSyncManager.get(activity).getCachedWorkersInstant(applyCompanyFilter = false)
            workersList = if (list.isNotEmpty()) list else if (allUnfiltered.isNotEmpty()) emptyList() else listOf(buildSelfFallbackWorkerNode())
            val viewingSelfNow = selectedWorker != null && isSelfNode(selectedWorker!!)
            selectedWorker = when {
                viewingSelfNow -> buildSelfFallbackWorkerNode()
                selectedWorker == null -> workersList.firstOrNull()
                else -> workersList.find { it.deviceId == selectedWorker?.deviceId } ?: workersList.firstOrNull()
            }
            if (showToast) {
                val compCount = FirebaseSyncManager.get(activity).getAllCompaniesInstant().size
                Toast.makeText(
                    activity,
                    "Firebase Live Synced: ${allUnfiltered.size} Workers across $compCount Companies",
                    Toast.LENGTH_SHORT
                ).show()
            }
            MasterQuestionNotifier.evaluateAndNotify(activity, allUnfiltered)
            renderCurrentTab()
        }
    }

    private fun isSelfNode(w: FirebaseWorkerNode): Boolean {
        return w.deviceId == FirebaseSyncManager.get(activity).deviceId()
    }

    private fun openMyOwnProfile() {
        if (activeTab != "PROFILE") previousTabBeforeProfile = activeTab
        selectedWorker = buildSelfFallbackWorkerNode()
        isWorkerEditUnlocked = false
        activeTab = "PROFILE"
        lastRenderedSnapshotKey = ""
        renderCurrentTab()
    }

    override fun handleBackPress(): Boolean {
        if (activeTab == "PROFILE") {
            activeTab = if (previousTabBeforeProfile == "PROFILE") "HOME" else previousTabBeforeProfile
            renderCurrentTab(preserveScroll = false)
            return true
        }
        if (activeTab != "HOME") {
            activeTab = "HOME"
            renderCurrentTab(preserveScroll = false)
            return true
        }
        return false
    }

    override fun openSwitchMyCompanySheet(lat: Double, lng: Double, nameHint: String) {
        val fb = FirebaseSyncManager.get(activity)
        val curComp = fb.getLocalProfile().companyName.ifBlank { "Saboo Silk Mills" }
        val dutyPrefs = activity.getSharedPreferences("auto_hajri_pro_prefs", Context.MODE_PRIVATE)
        val useLat = if (lat != 0.0) lat else (dutyPrefs.getString("last_live_lat", null)?.toDoubleOrNull() ?: store.getConfig().lat)
        val useLng = if (lng != 0.0) lng else (dutyPrefs.getString("last_live_lng", null)?.toDoubleOrNull() ?: store.getConfig().lng)
        MasterSheetUi.showSwitchMyCompanySheet(activity, curComp, useLat, useLng, nameHint) { newComp, sLat, sLng, rad ->
            fb.switchMasterSelfCompany(newComp, sLat, sLng, rad) {
                Toast.makeText(activity, "🏭 Switched to $newComp! Purane saare records safe hain.", Toast.LENGTH_LONG).show()
                refreshFirebaseData(showToast = false)
                renderCurrentTab(preserveScroll = false)
            }
        }
    }

    override fun focusWorkerById(deviceId: String) {
        val all = FirebaseSyncManager.get(activity).getCachedWorkersInstant(applyCompanyFilter = false, includeLeft = true)
        val found = all.find { it.deviceId == deviceId } ?: return
        if (activeTab != "PROFILE") previousTabBeforeProfile = activeTab
        selectedWorker = found
        isWorkerEditUnlocked = false
        activeTab = "PROFILE"
        renderCurrentTab(preserveScroll = false)
    }

    override fun onDestroy() {
        runCatching {
            (cachedSatMap?.parent as? ViewGroup)?.removeView(cachedSatMap)
            cachedSatMap?.destroy()
        }
        cachedSatMap = null
    }

    private fun buildSelfFallbackWorkerNode(): FirebaseWorkerNode {
        val prof = FirebaseSyncManager.get(activity).getLocalProfile()
        val cal = Calendar.getInstance()
        val monthMap = store.getMonthRecords(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH))
        val (_, dutyDate) = store.resolveShiftAndDutyDate()
        val todayRec = store.getRecord(dutyDate)
        val (dist, inZone, _) = store.getLastRadarSummary()
        val status = todayRec?.status ?: "PRESENT"
        val badge = when (status) {
            "DOUBLE" -> "PP"
            "WORKING" -> "⏳"
            "WORKING_DOUBLE" -> "P⏳"
            "SHIFT_CHANGE" -> "P⇄"
            "ABSENT" -> "A"
            else -> "P"
        }
        val cachedTopo = SpatialReinforcementEngine.getTopologySummary(activity, store)
        val cachedHealth = AppHealthManager.inspect(activity, store)
        return FirebaseWorkerNode(
            deviceId = prof.deviceId,
            name = prof.name.ifBlank { "Master Owner" },
            phone = prof.phone.ifBlank { "+91 —" },
            companyName = prof.companyName.ifBlank { "Saboo Silk Mills" },
            role = prof.role.ifBlank { "Master Admin • Owner" },
            deviceModel = prof.deviceModel,
            appVersion = BuildConfig.VERSION_NAME,
            lastActiveDate = dutyDate,
            lastSeenTime = SimpleDateFormat("hh:mm a", Locale.US).format(Date()),
            todayStatus = status,
            todayBadge = badge,
            inTime = todayRec?.dayTime?.ifBlank { todayRec.nightTime } ?: "08:00 AM",
            nightTime = todayRec?.nightTime ?: "",
            lastLat = store.getConfig().lat,
            lastLng = store.getConfig().lng,
            dutyLat = store.getConfig().lat,
            dutyLng = store.getConfig().lng,
            hasRealLiveGps = store.getConfig().isSet,
            dutyRadiusMeters = store.getConfig().radiusMeters,
            remoteRefApplied = true,
            roomMode = CompanyRoomGuard.getModeInt(activity),
            dwellMinutes = store.getConfig().dwellMinutes,
            weekOffDay = store.getConfig().weekOffDay,
            workerSettingsLockedByMaster = false,
            shiftSteps = OutOfBoxTruthEngine.getShiftSteps(activity, dutyDate, store.resolveShiftAndDutyDate().first),
            distanceMeters = if (dist >= 0f) dist else 0f,
            insideZone = inZone,
            isResident = false,
            aiScore = 95,
            aiMode = cachedTopo.statusHeadline,
            rlDriftMeters = cachedTopo.driftCorrectedMeters,
            rlConfidencePct = cachedTopo.confidencePct,
            rlWorkVoxels = cachedTopo.coreWorkVoxelCount,
            totalUnits = monthMap.values.sumOf { it.hajriUnits() },
            doubleCount = monthMap.values.count { it.status == "DOUBLE" },
            shiftChangeCount = monthMap.values.count { it.status == "SHIFT_CHANGE" },
            absentCount = monthMap.values.count { it.status == "ABSENT" },
            recordsMap = monthMap,
            permFineLoc = cachedHealth.permFineLoc,
            permBgLoc = cachedHealth.permBgLoc,
            gpsOn = cachedHealth.gpsOn,
            batteryUnrestricted = cachedHealth.batteryUnrestricted,
            batterySaverOn = cachedHealth.batterySaverOn,
            clockOk = cachedHealth.clockOk,
            notifAllowed = cachedHealth.notifAllowed,
            hasHealthTelemetry = true,
            healthSummary = cachedHealth.shortSummary()
        )
    }

    override fun renderCurrentTab(preserveScroll: Boolean) {
        if (!::viewportHost.isInitialized) return
        val savedScrollY = if (preserveScroll && ::viewportScroll.isInitialized) viewportScroll.scrollY else 0
        viewportHost.removeAllViews()
        when (activeTab) {
            "HOME" -> buildHomeTab(viewportHost)
            "WORKERS" -> buildWorkersTab(viewportHost)
            "PROFILE" -> buildProfileTab(viewportHost)
            "REPORTS" -> buildReportsTab(viewportHost)
            "MAP" -> buildMapTab(viewportHost)
            "SETTINGS" -> buildSettingsTab(viewportHost)
            else -> buildHomeTab(viewportHost)
        }
        renderBottomNav()
        if (preserveScroll && savedScrollY > 0) {
            viewportScroll.post { viewportScroll.scrollTo(0, savedScrollY) }
        }
    }

    private fun renderBottomNav() {
        bottomNavRow.removeAllViews()
        val tabs = listOf(
            Triple("HOME", "🏠", "Home"),
            Triple("WORKERS", "👥", "Workers"),
            Triple("REPORTS", "📊", "Reports"),
            Triple("MAP", "📍", "Live Zone"),
            Triple("SETTINGS", "⚙️", "More")
        )
        for ((key, icon, label) in tabs) {
            val isSelected = (activeTab == key) || (key == "WORKERS" && activeTab == "PROFILE")
            val item = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(6), dp(8), dp(6))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                background = if (isSelected) roundedRect("#EEF2FF", dp(12)) else null
                setOnClickListener {
                    activeTab = key
                    renderCurrentTab()
                }
            }
            item.addView(TextView(activity).apply {
                text = icon
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            })
            item.addView(TextView(activity).apply {
                text = label
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
                setTypeface(null, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(Color.parseColor(if (isSelected) "#3730A3" else "#64748B"))
            })
            bottomNavRow.addView(item)
        }
    }

    private fun buildMultiCompanySelectorBar(): View {
        val fb = FirebaseSyncManager.get(activity)
        val companies = fb.getAllCompaniesInstant()
        val allWorkersCount = fb.getCachedWorkersInstant(applyCompanyFilter = false).size
        val activeSlug = fb.getActiveCompanyFilterSlug()
        val activeComp = companies.find { it.companySlug == activeSlug }

        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = roundedRect("#EEF2FF", dp(14), "#6366F1", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(10)) }
        }

        val infoCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { showMultiCompanyDirectoryDialog() }
        }

        val headlineText = if (activeSlug == "__ALL__" || activeComp == null) {
            "🌐 All Companies (${companies.size} Units • $allWorkersCount Workers) ▾"
        } else {
            "🏭 ${activeComp.companyName} (${activeComp.workerCount} Workers) ▾"
        }
        val subText = if (activeSlug == "__ALL__" || activeComp == null) {
            "Tap to filter by specific company or manage 100+ units"
        } else {
            "📍 GPS: ${String.format(Locale.US, "%.4f, %.4f", activeComp.lat, activeComp.lng)} • Radius: ${activeComp.radiusMeters.toInt()}m"
        }

        infoCol.addView(TextView(activity).apply {
            text = headlineText
            setTextColor(Color.parseColor("#1E1B4B"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTypeface(null, Typeface.BOLD)
        })
        infoCol.addView(TextView(activity).apply {
            text = subText
            setTextColor(Color.parseColor("#4338CA"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9.5f)
        })
        bar.addView(infoCol)

        val btnSwitch = TextView(activity).apply {
            text = "🔄 Switch"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(9), dp(6), dp(9), dp(6))
            background = roundedRect("#4F46E5", dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(4), 0, dp(4), 0) }
            setOnClickListener { showMultiCompanyDirectoryDialog() }
        }
        val btnAdd = TextView(activity).apply {
            text = "➕ Unit"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(9), dp(6), dp(9), dp(6))
            background = roundedRect("#059669", dp(9))
            setOnClickListener { showCreateOrEditCompanyDialog(null) }
        }
        val btnSelfies = TextView(activity).apply {
            text = "📷 Selfies"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(9), dp(6), dp(9), dp(6))
            background = roundedRect("#7E22CE", dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, dp(4), 0) }
            setOnClickListener {
                val todayStr = AttendanceStore(activity).todayStr()
                val workerPairs = workersList.map { it.deviceId to it.name }
                MachineSelfieManager.showAllWorkersTodaySelfiesWindow(
                    activity,
                    workerPairs,
                    todayStr
                ) { devId, wName, dStr ->
                    val targetW = workersList.firstOrNull { it.deviceId == devId }
                    openMasterFullPhotoControl(devId, wName, dStr, targetW?.recordsMap?.get(dStr), targetW?.inTime ?: "")
                }
            }
        }
        bar.addView(btnSelfies)
        bar.addView(btnSwitch)
        bar.addView(btnAdd)
        return bar
    }

    private fun buildHomeTab(host: LinearLayout) {
        val fb = FirebaseSyncManager.get(activity)
        val activeComp = fb.getActiveCompanyProfile()
        val activeSlug = fb.getActiveCompanyFilterSlug()
        val list = workersList
        val totalCompanies = fb.getAllCompaniesInstant().size
        val totalWorkers = list.size
        val presentToday = list.count {
            it.todayStatus == "PRESENT" || it.todayStatus == "DOUBLE" ||
                it.todayStatus == "SHIFT_CHANGE" || it.todayStatus == "WORKING" ||
                it.todayStatus == "WORKING_DOUBLE"
        }
        val doubleToday = list.count { it.todayStatus == "DOUBLE" }
        val absentToday = list.count { it.todayStatus == "ABSENT" }
        val ratePct = if (list.isNotEmpty()) ((presentToday * 100) / list.size).coerceIn(0, 100) else 100
        val totalMonthUnits = list.sumOf { it.totalUnits }

        val hero = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(20))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#1E1B4B"), Color.parseColor("#312E81"), Color.parseColor("#4338CA"))
            ).apply {
                cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, dp(26).toFloat(), dp(26).toFloat(), dp(26).toFloat(), dp(26).toFloat())
            }
        }

        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = "👑 Master Auto Hajri"
            setTextColor(Color.parseColor("#FDE047"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
            setTypeface(null, Typeface.BOLD)
        })
        titleCol.addView(TextView(activity).apply {
            val scopeTitle = if (activeSlug == "__ALL__") "All Companies ($totalCompanies Units)" else activeComp.companyName
            text = "$scopeTitle • V${BuildConfig.VERSION_NAME} Enterprise Cloud"
            setTextColor(Color.parseColor("#C7D2FE"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
        })

        val btnMyProfile = TextView(activity).apply {
            text = "👑 My Profile"
            setTextColor(Color.parseColor("#1E1B4B"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = roundedRect("#FDE047", dp(12), "#F59E0B", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, dp(6), 0) }
            setOnClickListener { openMyOwnProfile() }
        }
        val btnCompactSwitch = TextView(activity).apply {
            text = "📅 Card"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(9), dp(6), dp(9), dp(6))
            background = roundedRect("#33FFFFFF", dp(12), "#55FFFFFF", dp(1))
            setOnClickListener { onSwitchToCalendarPopup() }
        }
        topBar.addView(titleCol)
        topBar.addView(btnMyProfile)
        topBar.addView(btnCompactSwitch)
        hero.addView(topBar)

        val activeBanner = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#10B981"), Color.parseColor("#84CC16"))
            ).apply { cornerRadius = dp(16).toFloat() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(12), 0, 0) }
            setOnClickListener { refreshFirebaseData(showToast = true) }
        }
        val bannerTextCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        bannerTextCol.addView(TextView(activity).apply {
            text = "✓ Multi-Company Enterprise Engine Active ($totalCompanies Units)"
            setTextColor(Color.parseColor("#022C22"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTypeface(null, Typeface.BOLD)
        })
        bannerTextCol.addView(TextView(activity).apply {
            text = "GPS • Silicon Step-Hub • Radio Wall-Shadow • 6s Live Sync"
            setTextColor(Color.parseColor("#064E3B"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
        })
        activeBanner.addView(bannerTextCol)
        hero.addView(activeBanner)

        val kpiRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(12), 0, 0) }
        }
        val kpis = listOf(
            Triple(totalWorkers.toString(), "Workers", "#0284C7"),
            Triple(presentToday.toString(), "Present", "#10B981"),
            Triple(doubleToday.toString(), "Double PP", "#F59E0B"),
            Triple(absentToday.toString(), "Absent", "#8B5CF6")
        )
        for ((num, lbl, hex) in kpis) {
            val tile = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(10), dp(6), dp(10))
                background = roundedRect(hex, dp(14))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(3), 0, dp(3), 0)
                }
                setOnClickListener {
                    activeTab = "WORKERS"
                    renderCurrentTab()
                }
            }
            tile.addView(TextView(activity).apply {
                text = num
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
            })
            tile.addView(TextView(activity).apply {
                text = lbl
                setTextColor(Color.parseColor("#F1F5F9"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9.5f)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
            })
            kpiRow.addView(tile)
        }
        hero.addView(kpiRow)
        host.addView(hero)

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(18))
        }

        body.addView(buildMultiCompanySelectorBar())

        val donutCard = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedRect("#FFFFFF", dp(18), "#E2E8F0", dp(1))
        }
        val donutView = DonutRingView(activity, ratePct, "#10B981").apply {
            layoutParams = LinearLayout.LayoutParams(dp(76), dp(76)).apply {
                setMargins(0, 0, dp(14), 0)
            }
        }
        val donutInfo = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        donutInfo.addView(TextView(activity).apply {
            text = "Overall Attendance (Today)"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            setTypeface(null, Typeface.BOLD)
        })
        donutInfo.addView(TextView(activity).apply {
            text = "Registered Units: $totalCompanies Companies • Active Phones: ${maxOf(totalWorkers, installStats.activeToday)}"
            setTextColor(Color.parseColor("#059669"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTypeface(null, Typeface.BOLD)
        })
        donutInfo.addView(TextView(activity).apply {
            text = "Duty Today: $presentToday Workers (12H Auto) • Total Month Units: $totalMonthUnits P"
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setPadding(0, dp(4), 0, 0)
        })
        donutCard.addView(donutView)
        donutCard.addView(donutInfo)
        body.addView(donutCard)

        body.addView(TextView(activity).apply {
            text = "Quick Executive Actions"
            setTextColor(Color.parseColor("#334155"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(4), dp(14), 0, dp(8))
        })
        val qaRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val qas = listOf(
            Triple("🏢", "Companies", "#EEF2FF") to { showMultiCompanyDirectoryDialog() },
            Triple("👥", "Workers", "#ECFDF5") to { activeTab = "WORKERS"; renderCurrentTab() },
            Triple("📍", "Live Zone", "#FEF3C7") to { activeTab = "MAP"; renderCurrentTab() },
            Triple("📤", "Invite APK", "#F3E8FF") to { shareWorkerApkLink() }
        )
        for ((meta, action) in qas) {
            val (ic, lbl, bg) = meta
            val btn = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(10), dp(6), dp(10))
                background = roundedRect(bg, dp(14), "#CBD5E1", dp(1))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(3), 0, dp(3), 0)
                }
                setOnClickListener { action() }
            }
            btn.addView(TextView(activity).apply {
                text = ic
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
                gravity = Gravity.CENTER
            })
            btn.addView(TextView(activity).apply {
                text = lbl
                setTextColor(Color.parseColor("#0F172A"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
            })
            qaRow.addView(btn)
        }
        body.addView(qaRow)

        val feedCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedRect("#FFFFFF", dp(18), "#E2E8F0", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(14), 0, 0) }
        }
        // V11.19 1-Tap Fix All Issues Banner on Home
        val homeIssueWorkers = list.filter { evaluateWorkerHealthBadge(it).level != "HEALTHY" }
        if (homeIssueWorkers.isNotEmpty()) {
            val fixBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(9), dp(12), dp(9))
                background = roundedRect("#FFF1F2", dp(13), "#FDA4AF", dp(1))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(10), 0, dp(2)) }
            }
            fixBar.addView(TextView(activity).apply {
                text = "🩺 ${homeIssueWorkers.size} workers need setup / update fix"
                setTextColor(Color.parseColor("#9F1239"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
                setTypeface(null, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            fixBar.addView(TextView(activity).apply {
                text = "🔊 Voice Fix All"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(11), dp(6), dp(11), dp(6))
                background = roundedRect("#E11D48", dp(9))
                setOnClickListener {
                    val fb = FirebaseSyncManager.get(activity)
                    var sentCnt = 0
                    for (iw in homeIssueWorkers) {
                        val b = evaluateWorkerHealthBadge(iw)
                        val nType = if (b.issues.any { it.contains("Phone", ignoreCase = true) }) "FIX_PHONE" else "FIX_HEALTH"
                        fb.sendRemoteHindiVoiceFix(iw.deviceId, iw.name)
                        fb.sendRemoteNudge(
                            iw.deviceId,
                            nType,
                            if (nType == "FIX_PHONE") "📱 Apna 10-Digit Mobile Number Daalein" else "🔊 Auto Hajri Voice Fix",
                            "Kripya Auto Hajri kholkar 1 tap mein fix karein (${b.issues.joinToString(", ")})."
                        )
                        sentCnt++
                    }
                    Toast.makeText(
                        activity,
                        "🔊 Sent In-App Hindi Voice Fix to all $sentCnt workers (No WhatsApp)!",
                        Toast.LENGTH_LONG
                    ).show()
                }
            })
            body.addView(fixBar)
        }

        val feedHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        feedHeader.addView(TextView(activity).apply {
            text = "⚡ Live Firebase Worker Feed (${list.size})"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        feedHeader.addView(TextView(activity).apply {
            text = "See All →"
            setTextColor(Color.parseColor("#4F46E5"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                activeTab = "WORKERS"
                renderCurrentTab()
            }
        })
        feedCard.addView(feedHeader)

        if (list.isEmpty()) {
            feedCard.addView(TextView(activity).apply {
                text = "Is company unit mein abhi koi worker assigned nahi hai. Upar '🔄 Switch' ya '👤 Worker Profile' se worker assign karein."
                setTextColor(Color.parseColor("#64748B"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                setPadding(0, dp(8), 0, dp(4))
            })
        } else {
            for (w in list.take(8)) {
                feedCard.addView(buildWorkerRowView(w))
            }
        }
        body.addView(feedCard)

        // V11.8 Master AI Daily Attendance Audit Agent Card
        val auditReport = MasterDailyAuditAgent.runDailyAudit(workersList, "Auto Hajri Fleet")
        val auditCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedRect("#0F172A", dp(18), if (auditReport.redFlags.isNotEmpty()) "#F43F5E" else "#10B981", dp(2))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(10), 0, dp(6)) }
        }
        auditCard.addView(TextView(activity).apply {
            text = "🤖 AI Daily Attendance Audit · ${auditReport.dateStr}"
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTypeface(null, Typeface.BOLD)
        })
        auditCard.addView(TextView(activity).apply {
            text = "✅ P: ${auditReport.verifiedPresent}  •  ⚡ PP: ${auditReport.verifiedDouble}  •  ⏳ Work: ${auditReport.workingNow}  •  P⇄ ${auditReport.shiftChangeCount}  •  ❌ A: ${auditReport.absentCount}"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(6), 0, dp(4))
        })
        val flagPreview = buildString {
            if (auditReport.redFlags.isEmpty()) {
                append("🟢 Zero fake P / room-sleep red flags detected today.\n")
            } else {
                append("🚨 Red Flags (${auditReport.redFlags.size}):\n")
                auditReport.redFlags.take(3).forEach { append("• ${it.detail}\n") }
            }
            if (auditReport.dormantAlerts.isNotEmpty()) {
                append("⚠️ Dormant / Incomplete Setup (${auditReport.dormantAlerts.size}):\n")
                auditReport.dormantAlerts.take(3).forEach { append("• ${it.detail}\n") }
            }
        }.trim()
        auditCard.addView(TextView(activity).apply {
            text = flagPreview
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setPadding(0, dp(2), 0, dp(8))
        })
        val btnShareAudit = TextView(activity).apply {
            text = "📤 Send Full AI Daily Audit to WhatsApp"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = roundedRect("#059669", dp(10))
            setPadding(dp(12), dp(9), dp(12), dp(9))
            setOnClickListener {
                runCatching {
                    val waIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, auditReport.shareableText)
                    }
                    activity.startActivity(Intent.createChooser(waIntent, "Send AI Daily Audit Report"))
                }
            }
        }
        auditCard.addView(btnShareAudit)
        body.addView(auditCard)
        host.addView(body)
    }

    private fun projectAllWorkers(list: List<FirebaseWorkerNode>): List<WorkerRadarProjection> {
        if (list.isEmpty()) return emptyList()
        val topo = SpatialReinforcementEngine.getTopologySummary(activity, store)
        val (cLat, cLng) = computeReferenceCenterLatLng(list, topo)
        return list.mapIndexed { idx, wk -> computeWorkerRadarProjection(wk, idx, cLat, cLng) }
    }

    private fun buildWorkerRowView(w: FirebaseWorkerNode): View {
        val topo = SpatialReinforcementEngine.getTopologySummary(activity, store)
        val (cLat, cLng) = computeReferenceCenterLatLng(workersList.ifEmpty { listOf(w) }, topo)
        val p = computeWorkerRadarProjection(w, 0, cLat, cLng)
        return buildProjectedWorkerRowView(p)
    }

    private data class WorkerHealthBadge(
        val level: String, // "HEALTHY", "WARNING", "CRITICAL", "OLD_APK"
        val label: String,
        val bgHex: String,
        val fgHex: String,
        val issues: List<String>
    )

    private fun evaluateWorkerHealthBadge(w: FirebaseWorkerNode): WorkerHealthBadge {
        val issues = mutableListOf<String>()
        if (!w.hasHealthTelemetry) {
            return WorkerHealthBadge(
                level = "OLD_APK",
                label = "⬆️ Old APK (v${w.appVersion.ifBlank { "?" }}) · Update Needed",
                bgHex = "#FEF3C7",
                fgHex = "#92400E",
                issues = listOf("Old App Version (Update to V11.11)")
            )
        }
        if (!w.permFineLoc) issues.add("📍 Location OFF")
        if (!w.permBgLoc) issues.add("📍 BG Loc OFF")
        if (!w.gpsOn) issues.add("📡 GPS OFF")
        if (w.batterySaverOn) issues.add("🔋 Battery Saver ON")
        if (!w.batteryUnrestricted) issues.add("⚡ Battery Restricted")
        if (!w.clockOk) issues.add("🕒 Clock Off")
        if (!w.notifAllowed) issues.add("🔕 Notif OFF")
        if (!AppHealthManager.isValidIndianMobile(w.phone)) issues.add("📱 Invalid Phone")

        if (issues.isEmpty()) {
            return WorkerHealthBadge(
                level = "HEALTHY",
                label = "🟢 App Healthy · All Permissions OK",
                bgHex = "#ECFDF5",
                fgHex = "#047857",
                issues = emptyList()
            )
        }
        val critical = !w.permFineLoc || !w.permBgLoc || !w.gpsOn || w.batterySaverOn
        return WorkerHealthBadge(
            level = if (critical) "CRITICAL" else "WARNING",
            label = (if (critical) "🔴 " else "🟡 ") + issues.joinToString(" · "),
            bgHex = if (critical) "#FFF1F2" else "#FFFBEB",
            fgHex = if (critical) "#BE123C" else "#92400E",
            issues = issues
        )
    }

    private fun buildProjectedWorkerRowView(p: WorkerRadarProjection): View {
        val w = p.worker
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = roundedRect("#F8FAFC", dp(14), "#E2E8F0", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(8), 0, 0) }
            setOnClickListener {
                if (activeTab != "PROFILE") previousTabBeforeProfile = activeTab
                selectedWorker = w
                isWorkerEditUnlocked = false
                activeTab = "PROFILE"
                renderCurrentTab()
            }
        }

        val initials = w.name.split(" ").mapNotNull { it.firstOrNull()?.uppercaseChar() }.take(2).joinToString("").ifBlank { "WK" }
        val avatar = TextView(activity).apply {
            text = initials
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTypeface(null, Typeface.BOLD)
            background = roundedRect(p.zoneColorHex, dp(20))
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                setMargins(0, 0, dp(10), 0)
            }
        }

        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(activity).apply {
            text = "${w.name} • ${p.zoneShortTag}"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTypeface(null, Typeface.BOLD)
        })
        col.addView(TextView(activity).apply {
            val distStr = formatDistanceReadable(p.effectiveDistM)
            text = "🏭 ${w.companyName} • Dist: $distStr (${p.compassDir}) • Steps: ${w.shiftSteps} • AI: ${w.aiScore}% • ${w.totalUnits}P"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
        })
        val healthBadge = evaluateWorkerHealthBadge(w)
        col.addView(TextView(activity).apply {
            text = healthBadge.label
            setTextColor(Color.parseColor(healthBadge.fgHex))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = roundedRect(healthBadge.bgHex, dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(4), 0, 0) }
        })

        val (bBg, bFg) = when (p.cleanBadge) {
            "PP" -> "#EEF2FF" to "#3730A3"
            "P" -> "#ECFDF5" to "#047857"
            "⏳", "P⏳" -> "#E0F2FE" to "#0369A1"
            "P⇄", "⇄" -> "#FEF3C7" to "#92400E"
            "A" -> "#FFE4E6" to "#9F1239"
            else -> "#F1F5F9" to "#475569"
        }
        val badgeView = TextView(activity).apply {
            text = p.cleanBadge
            setTextColor(Color.parseColor(bFg))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = roundedRect(bBg, dp(10))
        }

        row.addView(avatar)
        row.addView(col)
        row.addView(badgeView)
        return row
    }

    private fun buildWorkersTab(host: LinearLayout) {
        val list = workersList
        val projections = projectAllWorkers(list)
        host.addView(buildTopHeader("👥 Firebase Worker Directory (${projections.size})", "Unified Spatio-Temporal AI Status across all interfaces"))

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(18))
        }

        body.addView(buildMultiCompanySelectorBar())

        val floorCnt = projections.count { it.zoneCategory == "FLOOR" || it.zoneCategory == "WORKING" }
        val workingCnt = projections.count { it.zoneCategory == "WORKING" }
        val roomCnt = projections.count { it.zoneCategory == "ROOM" }
        val outsideCnt = projections.count { it.zoneCategory == "OUTSIDE" }
        val doubleCnt = projections.count { it.worker.todayStatus == "DOUBLE" }
        val healthIssueCnt = projections.count { evaluateWorkerHealthBadge(it.worker).level != "HEALTHY" }

        val filterScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
        }
        val filterRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val archivedWorkers = FirebaseSyncManager.get(activity).getArchivedWorkersInstant()
        val filters = listOf(
            "ALL" to "All (${projections.size})",
            "ISSUES" to "🩺 Health Issues ($healthIssueCnt)",
            "FLOOR" to "🟢 On Floor ($floorCnt)",
            "WORKING" to "⏳ Working Now ($workingCnt)",
            "ROOM" to "🟠 In Room ($roomCnt)",
            "OUTSIDE" to "🔴 Outside ($outsideCnt)",
            "DOUBLE" to "⚡ Double PP ($doubleCnt)",
            "LEFT" to "📦 Left (${archivedWorkers.size})"
        )
        for ((key, lbl) in filters) {
            val active = workerFilter == key
            val pill = TextView(activity).apply {
                text = lbl
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#475569"))
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = roundedRect(if (active) "#4F46E5" else "#FFFFFF", dp(16), "#CBD5E1", dp(1))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, dp(6), 0) }
                setOnClickListener {
                    workerFilter = key
                    renderCurrentTab()
                }
            }
            filterRow.addView(pill)
        }
        filterScroll.addView(filterRow)
        body.addView(filterScroll)

        // V11.15 Instant Worker Search Pill
        val searchWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(4), dp(10), dp(4))
            background = roundedRect("#FFFFFF", dp(14), "#CBD5E1", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(8), 0, dp(4)) }
        }
        val etSearchWk = EditText(activity).apply {
            hint = "🔍 Search worker by name or mobile..."
            setText(workerSearchQuery)
            setSelection(workerSearchQuery.length)
            setTextColor(Color.parseColor("#0F172A"))
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            background = null
            setSingleLine(true)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        searchWrap.addView(etSearchWk)
        if (workerSearchQuery.isNotBlank()) {
            searchWrap.addView(TextView(activity).apply {
                text = "✕"
                setTextColor(Color.parseColor("#64748B"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(8), dp(4), dp(4), dp(4))
                setOnClickListener {
                    workerSearchQuery = ""
                    renderCurrentTab(preserveScroll = true)
                }
            })
        }
        body.addView(searchWrap)

        // V11.16 1-Tap Smart Company Change / Archive Banner
        val switchCandidates = workersList.filter { it.switchSignalType == "OUTSIDE_JOB" && it.switchSignalDays >= 2 && it.employmentStatus != "LEFT_COMPANY" }
        if (switchCandidates.isNotEmpty() && workerFilter != "LEFT") {
            val cand = switchCandidates.first()
            val swCard = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(9), dp(12), dp(9))
                background = roundedRect("#FEF3C7", dp(12), "#F59E0B", dp(1))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(6), 0, dp(2)) }
            }
            swCard.addView(TextView(activity).apply {
                text = "⚠️ ${cand.name} (${cand.switchSignalDays}d at new job · ${String.format(Locale.US, "%.1f", cand.switchSignalDistKm)}km)"
                setTextColor(Color.parseColor("#92400E"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                setTypeface(null, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            swCard.addView(TextView(activity).apply {
                text = "📦 Archive"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = roundedRect("#D97706", dp(9))
                setOnClickListener {
                    FirebaseSyncManager.get(activity).archiveWorkerAsLeft(cand.deviceId, "OUTSIDE_JOB") {
                        Toast.makeText(activity, "📦 ${cand.name} archived (records kept safe).", Toast.LENGTH_SHORT).show()
                        renderCurrentTab(preserveScroll = true)
                    }
                }
            })
            body.addView(swCard)
        }

        // V11.15 1-Tap Bulk Remind All Issues Banner
        if (healthIssueCnt > 0 && (workerFilter == "ISSUES" || workerFilter == "ALL")) {
            val issueWorkers = projections.filter { evaluateWorkerHealthBadge(it.worker).level != "HEALTHY" }.map { it.worker }
            val bulkBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(9), dp(12), dp(9))
                background = roundedRect("#FFF1F2", dp(12), "#FDA4AF", dp(1))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(6), 0, dp(2)) }
            }
            bulkBar.addView(TextView(activity).apply {
                text = "🩺 $healthIssueCnt workers have setup / update issues"
                setTextColor(Color.parseColor("#9F1239"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                setTypeface(null, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            bulkBar.addView(TextView(activity).apply {
                text = "🔔 Remind All"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = roundedRect("#E11D48", dp(9))
                setOnClickListener {
                    val fb = FirebaseSyncManager.get(activity)
                    for (iw in issueWorkers) {
                        val b = evaluateWorkerHealthBadge(iw)
                        val nType = if (b.level == "OLD_APK") "UPDATE" else "FIX_HEALTH"
                        fb.sendRemoteNudge(
                            iw.deviceId,
                            nType,
                            if (nType == "UPDATE") "⬇️ Auto Hajri Update Zaroori Hai" else "🩺 Auto Hajri Setting Fix Karein",
                            "Kripya Auto Hajri kholkar apna setup / update fix kar lein (${b.issues.joinToString(", ")})."
                        )
                    }
                    Toast.makeText(activity, "🔔 Sent high-priority in-app reminder to ${issueWorkers.size} workers!", Toast.LENGTH_LONG).show()
                }
            })
            body.addView(bulkBar)
        }

        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        fun renderFilteredRows(queryText: String) {
            listContainer.removeAllViews()
            val q = queryText.trim().lowercase(Locale.US)
            if (workerFilter == "LEFT") {
                val leftFiltered = archivedWorkers.filter { w ->
                    q.isEmpty() || w.name.lowercase(Locale.US).contains(q) || w.phone.contains(q)
                }
                if (leftFiltered.isEmpty()) {
                    listContainer.addView(TextView(activity).apply {
                        text = "No archived / left workers."
                        setTextColor(Color.parseColor("#64748B"))
                        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
                        setPadding(dp(8), dp(16), dp(8), dp(8))
                    })
                } else {
                    for (aw in leftFiltered) {
                        val row = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(12), dp(10), dp(12), dp(10))
                            background = roundedRect("#FFFFFF", dp(14), "#E2E8F0", dp(1))
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { setMargins(0, dp(6), 0, 0) }
                            setOnClickListener {
                                previousTabBeforeProfile = activeTab
                                selectedWorker = aw
                                isWorkerEditUnlocked = false
                                activeTab = "PROFILE"
                                renderCurrentTab(preserveScroll = false)
                            }
                        }
                        val col = LinearLayout(activity).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        }
                        col.addView(TextView(activity).apply {
                            text = "📦 ${aw.name} · ${aw.totalUnits} Hajri"
                            setTextColor(Color.parseColor("#0F172A"))
                            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                            setTypeface(null, Typeface.BOLD)
                        })
                        col.addView(TextView(activity).apply {
                            text = "Old Unit: ${aw.archivedCompany.ifBlank { aw.companyName }} • Last: ${aw.lastActiveDate.ifBlank { "—" }}"
                            setTextColor(Color.parseColor("#64748B"))
                            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
                        })
                        row.addView(col)
                        row.addView(TextView(activity).apply {
                            text = "♻️ Restore"
                            setTextColor(Color.WHITE)
                            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
                            setTypeface(null, Typeface.BOLD)
                            setPadding(dp(10), dp(6), dp(10), dp(6))
                            background = roundedRect("#059669", dp(9))
                            setOnClickListener {
                                FirebaseSyncManager.get(activity).restoreArchivedWorker(aw.deviceId) {
                                    Toast.makeText(activity, "♻️ ${aw.name} restored to Active!", Toast.LENGTH_SHORT).show()
                                    renderCurrentTab(preserveScroll = true)
                                }
                            }
                        })
                        listContainer.addView(row)
                    }
                }
                return
            }
            val filtered = projections.filter { p ->
                val matchesZone = when (workerFilter) {
                    "ISSUES" -> evaluateWorkerHealthBadge(p.worker).level != "HEALTHY"
                    "FLOOR", "PRESENT" -> p.zoneCategory == "FLOOR" || p.zoneCategory == "WORKING"
                    "WORKING" -> p.zoneCategory == "WORKING"
                    "ROOM" -> p.zoneCategory == "ROOM"
                    "OUTSIDE" -> p.zoneCategory == "OUTSIDE"
                    "DOUBLE" -> p.worker.todayStatus == "DOUBLE"
                    else -> true
                }
                val matchesSearch = q.isEmpty() ||
                    p.worker.name.lowercase(Locale.US).contains(q) ||
                    p.worker.phone.contains(q) ||
                    p.worker.companyName.lowercase(Locale.US).contains(q)
                matchesZone && matchesSearch
            }
            if (filtered.isEmpty()) {
                listContainer.addView(TextView(activity).apply {
                    text = "No workers match this filter/search."
                    setTextColor(Color.parseColor("#64748B"))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
                    setPadding(dp(8), dp(16), dp(8), dp(8))
                })
            } else {
                for (p in filtered) {
                    listContainer.addView(buildProjectedWorkerRowView(p))
                }
            }
        }
        renderFilteredRows(workerSearchQuery)
        etSearchWk.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                workerSearchQuery = s?.toString().orEmpty()
                renderFilteredRows(workerSearchQuery)
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        body.addView(listContainer)
        host.addView(body)
    }

    private fun buildProfileTab(host: LinearLayout) {
        val baseNode = selectedWorker ?: workersList.firstOrNull() ?: buildSelfFallbackWorkerNode()
        val isSelf = isSelfNode(baseNode)
        val w = if (isSelf) buildSelfFallbackWorkerNode() else baseNode
        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            setBackgroundColor(Color.parseColor("#1E1B4B"))
        }
        topBar.addView(TextView(activity).apply {
            text = if (isSelf) "← Home" else "← Workers"
            setTextColor(Color.parseColor("#C7D2FE"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                activeTab = if (isSelf) "HOME" else "WORKERS"
                renderCurrentTab()
            }
        })
        topBar.addView(TextView(activity).apply {
            text = if (isSelf) "👑 My Profile" else "Worker Profile"
            setTextColor(if (isSelf) Color.parseColor("#FDE047") else Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val lockToggleBtn = TextView(activity).apply {
            text = if (isWorkerEditUnlocked) "🔓 Edit Unlocked (Tap to Lock)" else "🔒 Locked (Tap to Edit)"
            setTextColor(Color.parseColor(if (isWorkerEditUnlocked) "#022C22" else "#FDE047"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = roundedRect(
                if (isWorkerEditUnlocked) "#10B981" else "#33FFFFFF",
                dp(12),
                if (isWorkerEditUnlocked) "#059669" else "#FDE047",
                dp(1)
            )
            setOnClickListener {
                isWorkerEditUnlocked = !isWorkerEditUnlocked
                Toast.makeText(
                    activity,
                    if (isWorkerEditUnlocked) "🔓 Edit Mode UNLOCKED: Ab aap Calendar, Company Transfer, GPS aur Worker Systems edit kar sakte hain"
                    else "🔒 Scroll-Safe Lock ON: Galti se kuch edit nahi hoga",
                    Toast.LENGTH_SHORT
                ).show()
                renderCurrentTab()
            }
        }
        topBar.addView(lockToggleBtn)
        host.addView(topBar)

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(18))
        }

        val pCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = roundedRect("#FFFFFF", dp(18), "#E2E8F0", dp(1))
        }
        pCard.addView(TextView(activity).apply {
            text = "${w.name}  [${w.todayBadge}]"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17f)
            setTypeface(null, Typeface.BOLD)
        })
        pCard.addView(TextView(activity).apply {
            text = "📞 ${w.phone}  •  🏭 ${w.companyName}"
            setTextColor(Color.parseColor("#4F46E5"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(3), 0, 0)
        })
        // V11.11: Full Device Health Diagnostic Strip in Worker Profile + 1-Tap WhatsApp Fix Alert
        val profHealth = evaluateWorkerHealthBadge(w)
        val healthCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedRect(
                profHealth.bgHex,
                dp(12),
                if (profHealth.level == "HEALTHY") "#10B981" else if (profHealth.level == "CRITICAL") "#FB7185" else "#FBBF24",
                dp(1)
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(10), 0, 0) }
        }
        val hTop = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hTop.addView(TextView(activity).apply {
            text = "🩺 Device Health · ${if (profHealth.level == "HEALTHY") "All Clear" else profHealth.level}"
            setTextColor(Color.parseColor(profHealth.fgHex))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (isSelf) {
            hTop.addView(TextView(activity).apply {
                text = "🛠️ Open App Manager"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(9), dp(5), dp(9), dp(5))
                background = roundedRect("#4F46E5", dp(8))
                setOnClickListener { AppHealthManager.showManagerSheet(activity, store) { renderCurrentTab() } }
            })
        } else {
            hTop.addView(TextView(activity).apply {
                text = "🔔 Send Reminder"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(9), dp(5), dp(9), dp(5))
                background = roundedRect("#4F46E5", dp(8))
                setOnClickListener { showSendWorkerReminderDialog(w, profHealth.issues) }
            })
        }
        healthCard.addView(hTop)
        healthCard.addView(TextView(activity).apply {
            text = if (!w.hasHealthTelemetry) {
                "Worker purana app (v${w.appVersion.ifBlank { "?" }}) chala raha hai — live health telemetry ke liye V11.11 update bhejein."
            } else {
                val cFine = if (w.permFineLoc) "✓" else "✕"
                val cBg = if (w.permBgLoc) "✓" else "✕"
                val cGps = if (w.gpsOn) "✓" else "✕"
                val cBat = if (w.batteryUnrestricted) "✓" else "✕"
                val cSav = if (!w.batterySaverOn) "✓" else "✕ ON"
                "GPS Perm: $cFine  •  All-Time: $cBg  •  GPS Switch: $cGps\nBattery Unrestricted: $cBat  •  Battery Saver Off: $cSav  •  v${w.appVersion}"
            }
            setTextColor(Color.parseColor("#334155"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setPadding(0, dp(4), 0, 0)
        })
        pCard.addView(healthCard)
        pCard.addView(TextView(activity).apply {
            text = "👷 ${w.role} • Phone: ${w.deviceModel} • Seen: ${w.lastSeenTime}"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setPadding(0, dp(2), 0, 0)
        })

        val actionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(12), 0, 0) }
        }
        val btnCall = TextView(activity).apply {
            text = "📞 Call Worker"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = roundedRect("#059669", dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, dp(4), 0)
            }
            setOnClickListener {
                runCatching {
                    activity.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${w.phone}")))
                }
            }
        }
        val btnWa = TextView(activity).apply {
            text = "💬 WhatsApp"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = roundedRect("#4F46E5", dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(4), 0, 0, 0)
            }
            setOnClickListener {
                val digits = w.phone.filter { it.isDigit() }
                runCatching {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$digits")))
                }
            }
        }
        actionRow.addView(btnCall)
        actionRow.addView(btnWa)
        pCard.addView(actionRow)

        // V11.39: 1-Tap In-App Hindi Voice Fix Button (zero WhatsApp)
        val btnVoiceFix = TextView(activity).apply {
            text = "🔊 Send In-App Hindi Voice Fix (GPS / Permission Wizard)"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = roundedRect("#EA580C", dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(8), 0, 0) }
            setOnClickListener {
                val fb = FirebaseSyncManager.get(activity)
                fb.sendRemoteHindiVoiceFix(w.deviceId, w.name) { ok ->
                    Toast.makeText(
                        activity,
                        if (ok) "🔊 Hindi Voice Fix sent to ${w.name}'s app!" else "⚠️ Queued Hindi Voice Fix (will sync online)",
                        Toast.LENGTH_LONG
                    ).show()
                }
                fb.sendRemoteNudge(
                    w.deviceId,
                    "FIX_HEALTH",
                    "🔊 Auto Hajri: Setting Theek Karein",
                    "Kripya Auto Hajri kholein — Hindi voice aapko 10 second mein step-by-step guide karegi."
                )
            }
        }
        pCard.addView(btnVoiceFix)

        val sysCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedRect(
                if (isWorkerEditUnlocked) "#ECFDF5" else "#F8FAFC",
                dp(14),
                if (isWorkerEditUnlocked) "#10B981" else "#CBD5E1",
                dp(1)
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(10), 0, 0) }
        }

        val sysHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        sysHeader.addView(TextView(activity).apply {
            text = if (isWorkerEditUnlocked) "🔓 Master Controls UNLOCKED (Tap below or any Calendar Date)"
            else "🔒 Master Controls LOCKED (Scroll Safe · Tap to Unlock)"
            setTextColor(Color.parseColor(if (isWorkerEditUnlocked) "#047857" else "#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        sysHeader.setOnClickListener {
            isWorkerEditUnlocked = !isWorkerEditUnlocked
            renderCurrentTab()
        }
        sysCard.addView(sysHeader)

        fun requireUnlocked(action: () -> Unit) {
            if (!isWorkerEditUnlocked) {
                Toast.makeText(activity, "🔒 Scroll-Safe Lock ON hai! Edit karne ke liye upar '🔒 Locked (Tap to Edit)' dabayein.", Toast.LENGTH_SHORT).show()
            } else {
                action()
            }
        }

        val sysBtnRow1 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(8), 0, 0) }
        }

        val btnRefGps = TextView(activity).apply {
            text = if (isWorkerEditUnlocked) "📍 Reference GPS" else "🔒 Reference GPS"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(6), dp(8), dp(6), dp(8))
            background = roundedRect(if (isWorkerEditUnlocked) "#D97706" else "#94A3B8", dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, dp(3), 0)
            }
            setOnClickListener { requireUnlocked { showRemoteWorkerReferenceLockDialog(w) } }
        }

        val btnAllSystems = TextView(activity).apply {
            text = if (isWorkerEditUnlocked) "⚙️ Room & Systems" else "🔒 Room & Systems"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(6), dp(8), dp(6), dp(8))
            background = roundedRect(if (isWorkerEditUnlocked) "#4F46E5" else "#94A3B8", dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f).apply {
                setMargins(dp(3), 0, dp(3), 0)
            }
            setOnClickListener { requireUnlocked { showRemoteWorkerAllSystemsDialog(w) } }
        }

        val btnEditProf = TextView(activity).apply {
            text = if (isWorkerEditUnlocked) "✏️ Name/Role" else "🔒 Name/Role"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(6), dp(8), dp(6), dp(8))
            background = roundedRect(if (isWorkerEditUnlocked) "#0284C7" else "#94A3B8", dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f).apply {
                setMargins(dp(3), 0, 0, 0)
            }
            setOnClickListener { requireUnlocked { showEditWorkerDialog(w) } }
        }

        sysBtnRow1.addView(btnRefGps)
        sysBtnRow1.addView(btnAllSystems)
        sysBtnRow1.addView(btnEditProf)
        sysCard.addView(sysBtnRow1)

        val sysBtnRow2 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(6), 0, 0) }
        }
        val btnTransferCompany = TextView(activity).apply {
            text = if (isWorkerEditUnlocked) "🏢 Move to Another Company" else "🔒 Move to Another Company"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = roundedRect(if (isWorkerEditUnlocked) "#059669" else "#94A3B8", dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f).apply {
                setMargins(0, 0, dp(3), 0)
            }
            setOnClickListener { requireUnlocked { showReassignWorkerCompanyDialog(w) } }
        }
        val btnDeleteGhost = TextView(activity).apply {
            text = if (isWorkerEditUnlocked) "🗑️ Remove Device" else "🔒 Remove Device"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = roundedRect(if (isWorkerEditUnlocked) "#E11D48" else "#94A3B8", dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f).apply {
                setMargins(dp(3), 0, 0, 0)
            }
            setOnClickListener { requireUnlocked { confirmDeleteWorkerNodeDialog(w) } }
        }
        sysBtnRow2.addView(btnTransferCompany)
        if (!isSelf) {
            sysBtnRow2.addView(btnDeleteGhost)
        }
        sysCard.addView(sysBtnRow2)
        if (!isSelf) {
            val isLeft = w.employmentStatus == "LEFT_COMPANY"
            val btnArchive = TextView(activity).apply {
                text = if (isLeft) "♻️ Restore Worker to Active (Keep All History)"
                else if (isWorkerEditUnlocked) "📦 Mark as Left Company (Archive · Keep Records)"
                else "🔒 Mark as Left Company (Archive)"
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(10), dp(9), dp(10), dp(9))
                background = roundedRect(if (isLeft) "#059669" else if (isWorkerEditUnlocked) "#D97706" else "#94A3B8", dp(9))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(6), 0, 0) }
                setOnClickListener {
                    if (isLeft) {
                        FirebaseSyncManager.get(activity).restoreArchivedWorker(w.deviceId) {
                            Toast.makeText(activity, "♻️ ${w.name} restored to Active!", Toast.LENGTH_SHORT).show()
                            refreshFirebaseData()
                        }
                    } else {
                        requireUnlocked {
                            FirebaseSyncManager.get(activity).archiveWorkerAsLeft(w.deviceId, "MASTER_ARCHIVED") {
                                Toast.makeText(activity, "📦 ${w.name} archived! All earlier Hajri records kept safe.", Toast.LENGTH_LONG).show()
                                activeTab = "WORKERS"
                                refreshFirebaseData()
                            }
                        }
                    }
                }
            }
            sysCard.addView(btnArchive)
        } else {
            val btnSwitchSelf = TextView(activity).apply {
                text = "🔄 Switch My Company (Keep All Earlier Records)"
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(10), dp(9), dp(10), dp(9))
                background = roundedRect("#4F46E5", dp(9))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(6), 0, 0) }
                setOnClickListener { openSwitchMyCompanySheet() }
            }
            sysCard.addView(btnSwitchSelf)
        }

        pCard.addView(sysCard)

        val totalDays = maxOf(1, w.totalUnits + w.absentCount)
        val attRate = ((w.totalUnits * 100) / totalDays).coerceIn(0, 100)
        val kpiGrid = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(12), 0, 0) }
        }
        val pMetrics = listOf(
            "Attendance" to "$attRate%",
            "Total Hajri" to "${w.totalUnits} P",
            "Double PP" to "${w.doubleCount} PP",
            "Work Hours" to "${w.totalUnits * 12}h"
        )
        for ((k, v) in pMetrics) {
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(8), dp(6), dp(8))
                background = roundedRect("#F8FAFC", dp(12), "#E2E8F0", dp(1))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(2), 0, dp(2), 0)
                }
            }
            box.addView(TextView(activity).apply {
                text = v
                setTextColor(Color.parseColor("#0F172A"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                setTypeface(null, Typeface.BOLD)
            })
            box.addView(TextView(activity).apply {
                text = k
                setTextColor(Color.parseColor("#64748B"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9.5f)
            })
            kpiGrid.addView(box)
        }
        pCard.addView(kpiGrid)
        body.addView(pCard)

        val todayStrMaster = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        fun buildWorkerCardPage(y: Int, m: Int): PhysicalHajriCardView.CardPageData {
            val prefix = String.format(Locale.US, "%04d-%02d-", y, m + 1)
            val monthFiltered = w.recordsMap.filterKeys { it.startsWith(prefix) }
            return PhysicalHajriCardView.CardPageData(
                companyName = w.companyName,
                workerName = w.name,
                workerSubtitle = w.role.ifBlank { "12H Auto Shift" },
                year = y,
                monthZeroBased = m,
                recordsMap = monthFiltered,
                todayStr = todayStrMaster,
                selectedDateStr = null,
                weekOffDay = w.weekOffDay,
                activeLoomDates = MachineSelfieManager.computeRemoteWorkerLoomState(
                    year = y,
                    monthZeroBased = m,
                    todayStr = todayStrMaster,
                    todayRecordStatus = w.recordsMap[todayStrMaster]?.status ?: w.todayStatus,
                    insideZone = w.insideZone,
                    hasSelfie1 = todaySelfiePresence[w.deviceId]?.first == true,
                    hasSelfie2 = todaySelfiePresence[w.deviceId]?.second == true,
                    globalMode = selfieRulesSnapshot.globalMode,
                    override = selfieRulesSnapshot.overrides[w.deviceId]
                        ?: MachineSelfieManager.getLocalWorkerOverride(activity, w.deviceId),
                    lastActiveDate = w.lastActiveDate,
                    isResident = w.isResident
                ).first,
                pendingSelfieDates = MachineSelfieManager.computeRemoteWorkerLoomState(
                    year = y,
                    monthZeroBased = m,
                    todayStr = todayStrMaster,
                    todayRecordStatus = w.recordsMap[todayStrMaster]?.status ?: w.todayStatus,
                    insideZone = w.insideZone,
                    hasSelfie1 = todaySelfiePresence[w.deviceId]?.first == true,
                    hasSelfie2 = todaySelfiePresence[w.deviceId]?.second == true,
                    globalMode = selfieRulesSnapshot.globalMode,
                    override = selfieRulesSnapshot.overrides[w.deviceId]
                        ?: MachineSelfieManager.getLocalWorkerOverride(activity, w.deviceId),
                    lastActiveDate = w.lastActiveDate,
                    isResident = w.isResident
                ).second
            )
        }
        val physicalMasterCard = PhysicalHajriCardView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(10), 0, 0) }
            onSelectedDateSecondTap = { dStr ->
                openMasterFullPhotoControl(w.deviceId, w.name, dStr, w.recordsMap[dStr], w.inTime)
            }
        }
        physicalMasterCard.bind(
            data = buildWorkerCardPage(profileViewYear, profileViewMonth),
            pageProvider = { py, pm -> buildWorkerCardPage(py, pm) },
            onDateClick = { dStr ->
                val rec = w.recordsMap[dStr]
                if (!isWorkerEditUnlocked) {
                    Toast.makeText(
                        activity,
                        "🔒 Scroll-Safe Lock ON: Date $dStr edit karne ke liye upar '🔒 Locked (Tap to Edit)' dabayein",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    showMasterOverrideDateDialog(w, dStr, rec)
                }
            },
            onMonthFlip = { delta ->
                val c = Calendar.getInstance().apply {
                    clear()
                    set(profileViewYear, profileViewMonth, 1)
                    add(Calendar.MONTH, delta)
                }
                profileViewYear = c.get(Calendar.YEAR)
                profileViewMonth = c.get(Calendar.MONTH)
                renderCurrentTab(preserveScroll = true)
            }
        )
        body.addView(physicalMasterCard)

        val topo = SpatialReinforcementEngine.getTopologySummary(activity, store)
        val (cLat, cLng) = computeReferenceCenterLatLng(workersList, topo)
        val proj = computeWorkerRadarProjection(w, 0, cLat, cLng)

        val aiCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedRect("#FFFFFF", dp(18), "#E2E8F0", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(12), 0, 0) }
        }
        aiCard.addView(TextView(activity).apply {
            text = "🧠 Out-of-the-Box Truth Engine (Silicon Step-Hub + Radio Wall-Shadow)"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTypeface(null, Typeface.BOLD)
        })
        aiCard.addView(TextView(activity).apply {
            val refLabel = if (w.remoteRefApplied) "✓ Master Reference Seed Active" else "Auto Seed Active"
            val coordsStr = if (w.lastLat != 0.0) String.format(Locale.US, "%.5f, %.5f", w.lastLat, w.lastLng) else "Waiting GPS"
            text = "• Live Status: ${proj.zoneHeadline}\n" +
                "• Silicon Shift Steps: ${w.shiftSteps} steps · Work Match: ${w.aiScore}%\n" +
                "• Worker Live GPS: $coordsStr (${formatDistanceReadable(proj.effectiveDistM)} · ${proj.compassDir})\n" +
                "• ${proj.calibrationLine} · $refLabel\n" +
                "• Today In: ${w.inTime} | Night: ${w.nightTime.ifBlank { "—" }}"
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setPadding(0, dp(4), 0, 0)
        })
        body.addView(aiCard)
        host.addView(body)
    }

    private fun buildReportsTab(host: LinearLayout) {
        val list = workersList
        host.addView(buildTopHeader("📊 Attendance Analytics & Reports", "Per-Company or Enterprise-Wide 30-Day Trend & 1-Tap Excel/WhatsApp Export"))

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(18))
        }

        body.addView(buildMultiCompanySelectorBar())

        val chartCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedRect("#FFFFFF", dp(18), "#E2E8F0", dp(1))
        }
        chartCard.addView(TextView(activity).apply {
            text = "📈 Attendance Trend (Last 30 Days)"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTypeface(null, Typeface.BOLD)
        })
        chartCard.addView(TrendChartView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(120)
            ).apply { setMargins(0, dp(8), 0, 0) }
        })
        body.addView(chartCard)

        val expCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedRect("#FFFFFF", dp(18), "#E2E8F0", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(12), 0, 0) }
        }
        expCard.addView(TextView(activity).apply {
            text = "Export Scoped Workers Monthly Hajri Report (${list.size} Workers)"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(10))
        })

        val expRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnCsv = TextView(activity).apply {
            text = "📊 Excel CSV"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), dp(10), dp(8), dp(10))
            background = roundedRect("#059669", dp(12))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, dp(4), 0)
            }
            setOnClickListener { exportAllWorkersCsv(list) }
        }
        val btnWaReport = TextView(activity).apply {
            text = "📤 WhatsApp Report"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), dp(10), dp(8), dp(10))
            background = roundedRect("#0284C7", dp(12))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(4), 0, 0, 0)
            }
            setOnClickListener { shareSummaryReportViaWhatsApp(list) }
        }
        val btnPayroll = TextView(activity).apply {
            text = "💰 Payroll CSV"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), dp(10), dp(8), dp(10))
            background = roundedRect("#7C3AED", dp(12))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(4), 0, 0, 0)
            }
            setOnClickListener { MasterPayrollExporter.promptAndExport(activity, list) }
        }
        expRow.addView(btnCsv)
        expRow.addView(btnWaReport)
        expRow.addView(btnPayroll)
        expCard.addView(expRow)
        body.addView(expCard)
        host.addView(body)
    }

    private fun formatDistanceReadable(meters: Float): String {
        return if (meters >= 1000f) {
            String.format(Locale.US, "%.1f km", meters / 1000f)
        } else {
            "${meters.toInt()}m"
        }
    }

    private fun computeReferenceCenterLatLng(
        list: List<FirebaseWorkerNode>,
        topo: SpatialTopologySummary
    ): Pair<Double, Double> {
        val fb = FirebaseSyncManager.get(activity)
        val activeComp = fb.getActiveCompanyProfile()
        if (activeComp.floorLat > 1.0 && activeComp.floorLng > 1.0) {
            return activeComp.floorLat to activeComp.floorLng
        }
        if (topo.convergedLat > 1.0 && topo.convergedLng > 1.0) {
            return topo.convergedLat to topo.convergedLng
        }
        val inZoneValid = list.filter { it.insideZone && it.hasRealLiveGps && it.lastLat > 1.0 && it.lastLng > 1.0 }
        if (inZoneValid.isNotEmpty()) {
            return inZoneValid.map { it.lastLat }.average() to inZoneValid.map { it.lastLng }.average()
        }
        return 21.39701 to 72.93793
    }

    private fun computeWorkerRadarProjection(
        w: FirebaseWorkerNode,
        index: Int,
        centerLat: Double,
        centerLng: Double
    ): WorkerRadarProjection {
        val dN = if (w.lastLat > 1.0) (w.lastLat - centerLat) * 111_320.0 else 0.0
        val dE = if (w.lastLng > 1.0) (w.lastLng - centerLng) * 111_320.0 * kotlin.math.cos(centerLat * Math.PI / 180.0) else 0.0
        val rawGpsDistM = kotlin.math.hypot(dE, dN).toFloat()

        val isStaticDutyFallback = !w.hasRealLiveGps || w.isSeedEchoZeroSteps || (rawGpsDistM < 42f && w.distanceMeters > 45f)
        val isCrossContinentGps = rawGpsDistM > 50_000f

        val rawDistM = when {
            isCrossContinentGps -> w.distanceMeters.coerceAtLeast(0f)
            isStaticDutyFallback -> if (w.distanceMeters > 0f) w.distanceMeters else rawGpsDistM
            w.distanceMeters > 0f -> w.distanceMeters
            else -> rawGpsDistM
        }

        // Spatio-Temporal Bayesian Zone Classification:
        // A worker with 0 physical steps who is a Room Resident, has a locked Room Pin,
        // finished their morning AM shift while it's now Night Shift, or echoed the static duty seed
        // is in the COMPANY ROOM / OFF-DUTY REST zone — NEVER on the active Machine Floor!
        val maxAllowedFence = w.dutyRadiusMeters.coerceAtLeast(150f) * 1.45f
        val isOutside = w.aiLearnedZoneOverride == "OUTSIDE" ||
            !w.insideZone || rawDistM > 260f || rawDistM > maxAllowedFence

        // V11.38 Honest Real-GPS Zone Classification (Zero Fake 168m / 310m Projections):
        val isGpsOff = w.hasHealthTelemetry && !w.gpsOn
        val isHeartbeatStale = w.lastUpdatedMs > 0L && (System.currentTimeMillis() - w.lastUpdatedMs) > 60L * 60L * 1000L
        val isExplicitCommuter = w.roomMode == 3
        val isActualRoomResident = !isExplicitCommuter && (
            w.roomMode == 1 ||
                w.roomMode == 2 ||
                w.hasLockedRoomPin ||
                w.aiLearnedZoneOverride == "ROOM"
            )

        val isLearnedRoomOrZeroStepResident = !isOutside && !isGpsOff && isActualRoomResident && w.aiLearnedZoneOverride != "FLOOR" && (
            w.aiLearnedZoneOverride == "ROOM" ||
                w.shiftSteps == 0 ||
                (w.shiftSteps < 45 && w.hasLockedRoomPin)
            )

        val isWorkingNow = !isOutside && !isGpsOff && !isLearnedRoomOrZeroStepResident && (
            w.todayStatus == "WORKING" || w.todayStatus == "WORKING_DOUBLE" || w.shiftSteps >= 80
            )

        val isIdleZeroSteps = !isOutside && !isGpsOff && !isLearnedRoomOrZeroStepResident && w.shiftSteps == 0

        val zoneCat = when {
            isGpsOff || isOutside -> "OUTSIDE"
            isLearnedRoomOrZeroStepResident -> "ROOM"
            isWorkingNow -> "WORKING"
            isIdleZeroSteps -> "IDLE_FLOOR"
            else -> "FLOOR"
        }

        // V11.38: Always use REAL GPS distance & real bearing — NEVER invent 168m North-West or 310m!
        val effectiveDistM = rawDistM

        val bearingRad = if (!isCrossContinentGps && rawGpsDistM >= 2f) {
            ((kotlin.math.atan2(dE, dN) + 2.0 * Math.PI) % (2.0 * Math.PI))
        } else {
            val baseDeg = (((w.deviceId.hashCode() and 0x7FFFFFFF) % 360 + index * 67) % 360)
            baseDeg * Math.PI / 180.0
        }

        val compassDir = if (!w.hasRealLiveGps && effectiveDistM < 2f) {
            "No Live GPS"
        } else if (effectiveDistM < 6f && zoneCat == "FLOOR") {
            "Floor Center"
        } else {
            val deg = ((bearingRad * 180.0 / Math.PI) + 360.0) % 360.0
            val dirs = arrayOf("North", "North-East", "East", "South-East", "South", "South-West", "West", "North-West")
            val idx = (((deg + 22.5) % 360.0) / 45.0).toInt().coerceIn(0, 7)
            dirs[idx]
        }

        val cleanBadge = if ((isOutside || isGpsOff) && (w.todayBadge == "⏳" || w.todayStatus == "WORKING")) {
            "·"
        } else if ((isOutside || isGpsOff) && (w.todayBadge == "P⏳" || w.todayStatus == "WORKING_DOUBLE")) {
            "P"
        } else if (!isActualRoomResident && w.todayBadge == "🏠") {
            "·"
        } else {
            w.todayBadge
        }

        val distFormatted = if (!w.hasRealLiveGps && effectiveDistM < 2f) "No Live GPS" else formatDistanceReadable(effectiveDistM)
        val isVillageLeaveDist = effectiveDistM >= 35_000f
        val (headline, shortTag, colorHex) = when {
            isGpsOff -> Triple(
                "🔴 GPS OFF · Last Known ($distFormatted · ${w.lastSeenTime})",
                "GPS OFF",
                "#DC2626"
            )
            zoneCat == "OUTSIDE" -> if (isVillageLeaveDist) {
                Triple(
                    "🏖️ On Village Leave / Out of Station ($distFormatted away · Attendance Paused)",
                    "🏖️ Village Leave",
                    "#E11D48"
                )
            } else {
                Triple(
                    "🔴 Outside Company ($distFormatted away · Off-Floor)",
                    "Outside Gate",
                    "#E11D48"
                )
            }
            zoneCat == "ROOM" -> Triple(
                "🟠 In Company Room ($distFormatted · ${w.shiftSteps} Steps)",
                "Company Room",
                "#D97706"
            )
            zoneCat == "WORKING" -> Triple(
                "⏳ Active Working on Machine Floor ($distFormatted · ${w.shiftSteps} Steps)",
                "Working Floor",
                "#0284C7"
            )
            zoneCat == "IDLE_FLOOR" -> if (isHeartbeatStale) {
                Triple(
                    "⏳ Stale GPS · Last seen ${w.lastSeenTime} ($distFormatted · ${w.shiftSteps} Steps)",
                    "Stale · ${w.lastSeenTime}",
                    "#64748B"
                )
            } else {
                Triple(
                    "🟡 Inside Factory (Idle · $distFormatted · ${w.shiftSteps} Steps)",
                    "Idle on Floor",
                    "#CA8A04"
                )
            }
            else -> Triple(
                "🟢 Verified on Machine Floor ($distFormatted · ${w.shiftSteps} Steps)",
                "Machine Floor",
                "#059669"
            )
        }

        val calibrationLine = when (zoneCat) {
            "OUTSIDE" -> if (isVillageLeaveDist) {
                "🏖️ Village / Chhutti Protection Active ($distFormatted away) — False Village Hajri Blocked; Auto-Resumes on Factory Gate Return"
            } else {
                "🚫 Outside Factory Perimeter ($distFormatted away) — Auto-Dwelling Paused until Gate Re-Entry"
            }
            "ROOM" -> "🧠 AI Spatio-Temporal Filter: 0 Physical Steps + Room Resident Signature — Filtered out of Machine Floor into Company Room Zone"
            "IDLE_FLOOR" -> "🟡 Commuter Inside Factory Gate (0 Steps) — Waiting for Floor Movement (Not a Company Room Resident)"
            else -> {
                val shiftM = w.rlDriftMeters.toInt()
                if (shiftM > 0) {
                    "🎯 AI Floor Calibration: Gate Lock se +${shiftM}m andar Machine Floor par auto-corrected (${w.rlConfidencePct}% Accuracy)"
                } else {
                    "🎯 AI Floor Calibration: Direct Machine Floor GPS + Step-Hub Verified (${w.rlConfidencePct}% Accuracy)"
                }
            }
        }

        return WorkerRadarProjection(
            worker = w,
            effectiveDistM = effectiveDistM,
            bearingRad = bearingRad,
            compassDir = compassDir,
            zoneCategory = zoneCat,
            cleanBadge = cleanBadge,
            zoneHeadline = headline,
            zoneShortTag = shortTag,
            zoneColorHex = colorHex,
            calibrationLine = calibrationLine
        )
    }

    private fun openCoordinateInGoogleMaps(lat: Double, lng: Double, label: String) {
        if (lat == 0.0 && lng == 0.0) {
            Toast.makeText(activity, "GPS coordinate abhi available nahi hai", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            val encoded = Uri.encode(label)
            val uri = Uri.parse("geo:$lat,$lng?q=$lat,$lng($encoded)")
            val mapIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage("com.google.android.apps.maps")
            }
            if (mapIntent.resolveActivity(activity.packageManager) != null) {
                activity.startActivity(mapIntent)
            } else {
                activity.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/search/?api=1&query=$lat,$lng"))
                )
            }
        }
    }

    private fun buildMapTab(host: LinearLayout) {
        val rawList = if (workersList.isNotEmpty()) workersList else listOf(buildSelfFallbackWorkerNode())
        val topo = SpatialReinforcementEngine.getTopologySummary(activity, store)
        val (centerLat, centerLng) = computeReferenceCenterLatLng(rawList, topo)
        val activeComp = FirebaseSyncManager.get(activity).getActiveCompanyProfile()

        val allProjections = rawList.mapIndexed { idx, wk ->
            computeWorkerRadarProjection(wk, idx, centerLat, centerLng)
        }
        val filteredProjections = allProjections.filter { p ->
            when (mapZoneFilter) {
                "FLOOR" -> p.zoneCategory == "FLOOR" || p.zoneCategory == "IDLE_FLOOR"
                "WORKING" -> p.zoneCategory == "WORKING"
                "ROOM" -> p.zoneCategory == "ROOM"
                "OUTSIDE" -> p.zoneCategory == "OUTSIDE"
                else -> true
            }
        }.ifEmpty { allProjections }

        val selProj = filteredProjections.find { it.worker.deviceId == selectedWorker?.deviceId }
            ?: allProjections.find { it.worker.deviceId == selectedWorker?.deviceId }
            ?: filteredProjections.first()
        val sel = selProj.worker

        host.addView(
            buildTopHeader(
                "🛰️ Live Location & Satellite Zone",
                "Real HD Satellite / Street Map • 150m Geofence • Tap Any Pin or Zone Filter"
            )
        )

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(18))
        }

        body.addView(buildMultiCompanySelectorBar())

        val floorCount = allProjections.count { it.zoneCategory == "FLOOR" || it.zoneCategory == "IDLE_FLOOR" }
        val workingCount = allProjections.count { it.zoneCategory == "WORKING" }
        val roomCount = allProjections.count { it.zoneCategory == "ROOM" }
        val outsideCount = allProjections.count { it.zoneCategory == "OUTSIDE" }

        // Interactive Tappable Zone KPI Strip
        val zoneStrip = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(10)) }
        }
        val zoneSummaryItems = listOf(
            Triple("FLOOR", "$floorCount|Floor", "#ECFDF5" to "#047857"),
            Triple("WORKING", "$workingCount|Working", "#E0F2FE" to "#0369A1"),
            Triple("ROOM", "$roomCount|In Room", "#FEF3C7" to "#B45309"),
            Triple("OUTSIDE", "$outsideCount|Outside", "#FFE4E6" to "#BE123C")
        )
        for ((zoneKey, dataStr, colors) in zoneSummaryItems) {
            val parts = dataStr.split("|")
            val cnt = parts[0]
            val lbl = parts[1]
            val (bg, fg) = colors
            val isActive = mapZoneFilter == zoneKey
            val pill = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(9), dp(4), dp(9))
                background = roundedRect(
                    if (isActive) fg else bg,
                    dp(14),
                    fg,
                    dp(if (isActive) 2 else 1)
                )
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(3), 0, dp(3), 0)
                }
                setOnClickListener {
                    mapZoneFilter = if (mapZoneFilter == zoneKey) "ALL" else zoneKey
                    renderCurrentTab(preserveScroll = true)
                }
            }
            pill.addView(TextView(activity).apply {
                text = cnt
                setTextColor(Color.parseColor(if (isActive) "#FFFFFF" else fg))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
            })
            pill.addView(TextView(activity).apply {
                text = lbl
                setTextColor(Color.parseColor(if (isActive) "#F8FAFC" else fg))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9.5f)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
            })
            zoneStrip.addView(pill)
        }
        body.addView(zoneStrip)

        // V11.38: 1-Tap Reset Stuck Room Flags button (clears old ROOM overrides / false residents in Firebase)
        val stuckRoomCnt = allProjections.count { p ->
            p.worker.isResident || p.worker.hasLockedRoomPin || p.worker.aiLearnedZoneOverride == "ROOM" || p.zoneCategory == "ROOM"
        }
        if (stuckRoomCnt > 0) {
            val resetRoomBtn = TextView(activity).apply {
                text = "🧹 Reset Stuck Company Room Flags ($stuckRoomCnt) → Set All to Real GPS Commuter"
                setTextColor(Color.parseColor("#92400E"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(9), dp(12), dp(9))
                background = roundedRect("#FEF3C7", dp(12), "#F59E0B", dp(1))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, 0, dp(10)) }
                setOnClickListener {
                    text = "⏳ Clearing stuck Room flags in Firebase..."
                    isEnabled = false
                    FirebaseSyncManager.get(activity).resetAllStuckRoomFlags { cleared ->
                        Toast.makeText(
                            activity,
                            "✅ Cleared $cleared worker room flags! Real GPS locations active.",
                            Toast.LENGTH_LONG
                        ).show()
                        renderCurrentTab(preserveScroll = true)
                    }
                }
            }
            body.addView(resetRoomBtn)
        }

        // V11.12 Map Mode Switcher (Satellite | Street | Radar) + Live Sync Button
        val modeBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = roundedRect("#E2E8F0", dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(8)) }
        }
        val modes = listOf(
            "SATELLITE" to "🛰️ Satellite",
            "STREET" to "🗺️ Street",
            "RADAR" to "📡 Radar"
        )
        for ((mKey, mLbl) in modes) {
            val active = mapViewMode == mKey
            modeBar.addView(TextView(activity).apply {
                text = mLbl
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#334155"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(8), dp(7), dp(8), dp(7))
                background = if (active) roundedRect("#1E1B4B", dp(10)) else null
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    if (mapViewMode != mKey) {
                        mapViewMode = mKey
                        renderCurrentTab(preserveScroll = true)
                    }
                }
            })
        }
        modeBar.addView(TextView(activity).apply {
            text = "🔄 Live"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#047857"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = roundedRect("#ECFDF5", dp(10), "#10B981", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(4), 0, 0, 0) }
            setOnClickListener { refreshFirebaseData(showToast = true) }
        })
        body.addView(modeBar)

        // Rounded Map Container (HD Satellite / Street WebView OR Offline Tactical Radar)
        val mapCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = roundedRect("#0F172A", dp(18), "#334155", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(350)
            )
            clipToOutline = true
        }
        val blueprint = AutonomousFactoryMapper.getBlueprintSummary(activity, store)
        if (mapViewMode == "RADAR") {
            val radarView = RadarZoneView(
                context = activity,
                projections = filteredProjections,
                selectedId = sel.deviceId,
                topo = topo,
                blueprint = blueprint,
                centerLat = centerLat,
                centerLng = centerLng,
                onWorkerPinTapped = { tappedWorker ->
                    selectedWorker = tappedWorker
                    renderCurrentTab(preserveScroll = true)
                }
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                )
            }
            mapCard.addView(radarView)
        } else {
            val pinList = filteredProjections.map { p ->
                val wk = p.worker
                val init = wk.name.split(" ").mapNotNull { it.firstOrNull()?.uppercaseChar() }.take(2).joinToString("").ifBlank { "WK" }
                val firstName = wk.name.trim().split(" ").firstOrNull()?.take(9).orEmpty().ifBlank { "Worker" }
                val rawD = if (wk.lastLat != 0.0 && wk.lastLng != 0.0) {
                    store.calculateDistanceMeters(wk.lastLat, wk.lastLng, centerLat, centerLng)
                } else p.effectiveDistM
                LiveSatelliteMapView.MapWorkerPin(
                    deviceId = wk.deviceId,
                    initials = init,
                    shortName = firstName,
                    distLabel = formatDistanceReadable(p.effectiveDistM),
                    effectiveDistM = p.effectiveDistM,
                    rawDistM = rawD,
                    bearingRad = p.bearingRad,
                    zone = p.zoneCategory,
                    colorHex = p.zoneColorHex,
                    lat = wk.lastLat,
                    lng = wk.lastLng,
                    hasRealGps = wk.hasRealLiveGps
                )
            }
            val workersJson = LiveSatelliteMapView.buildWorkersJson(pinList, centerLat, centerLng)
            val centerKey = String.format(Locale.US, "%.4f,%.4f", centerLat, centerLng)
            val onPinTap: (String) -> Unit = { devId ->
                val match = allProjections.find { it.worker.deviceId == devId }?.worker
                if (match != null) {
                    selectedWorker = match
                    renderCurrentTab(preserveScroll = true)
                }
            }
            val satMap = if (cachedSatMap != null && cachedSatMapCenterKey == centerKey) {
                val reused = cachedSatMap!!
                (reused.parent as? ViewGroup)?.removeView(reused)
                reused.updateMapState(
                    workersJson,
                    sel.deviceId,
                    mapViewMode,
                    activeComp.radiusMeters.coerceAtLeast(100f),
                    onPinTap
                )
                reused
            } else {
                runCatching {
                    (cachedSatMap?.parent as? ViewGroup)?.removeView(cachedSatMap)
                    cachedSatMap?.destroy()
                }
                LiveSatelliteMapView(
                    context = activity,
                    centerLat = centerLat,
                    centerLng = centerLng,
                    factoryName = activeComp.companyName,
                    radiusMeters = activeComp.radiusMeters.coerceAtLeast(100f),
                    initialStyle = mapViewMode,
                    workersJson = workersJson,
                    selectedDeviceId = sel.deviceId,
                    onWorkerTapped = onPinTap
                ).also {
                    cachedSatMap = it
                    cachedSatMapCenterKey = centerKey
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.MATCH_PARENT
                )
            }
            mapCard.addView(satMap)
        }
        body.addView(mapCard)

        val legendRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(6), dp(6), dp(2))
        }
        legendRow.addView(TextView(activity).apply {
            val filterNote = if (mapZoneFilter == "ALL") "Showing All (${filteredProjections.size})" else "Filter: $mapZoneFilter (${filteredProjections.size}) · Tap tile to clear"
            text = "🟢 ${activeComp.radiusMeters.toInt()}m Floor  •  🟣 260m Buffer  •  $filterNote"
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9.5f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
        })
        body.addView(legendRow)

        // V11.12 Sleek Selected Worker Spotlight Card
        val selCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(15), dp(14), dp(15), dp(14))
            background = roundedRect("#FFFFFF", dp(20), "#4F46E5", dp(2))
            elevation = dp(4).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(8), 0, 0) }
        }

        val selHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val selInitials = sel.name.split(" ").mapNotNull { it.firstOrNull()?.uppercaseChar() }.take(2).joinToString("").ifBlank { "WK" }
        selHeader.addView(TextView(activity).apply {
            text = selInitials
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTypeface(null, Typeface.BOLD)
            background = roundedRect(selProj.zoneColorHex, dp(22))
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                setMargins(0, 0, dp(10), 0)
            }
        })
        val selTitleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        selTitleCol.addView(TextView(activity).apply {
            text = "${sel.name}  [${selProj.cleanBadge}]"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            setTypeface(null, Typeface.BOLD)
        })
        selTitleCol.addView(TextView(activity).apply {
            val seen = sel.lastSeenTime.ifBlank { sel.inTime }
            text = "🟢 Seen: $seen  •  In: ${sel.inTime}"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
        })
        selHeader.addView(selTitleCol)
        selHeader.addView(TextView(activity).apply {
            text = "${formatDistanceReadable(selProj.effectiveDistM)}\n${selProj.compassDir}"
            gravity = Gravity.END
            setTextColor(Color.parseColor("#4F46E5"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTypeface(null, Typeface.BOLD)
        })
        selCard.addView(selHeader)

        selCard.addView(TextView(activity).apply {
            text = selProj.zoneHeadline
            setTextColor(Color.parseColor(selProj.zoneColorHex))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(8), 0, 0)
        })

        // Inline Device Health Pill on Selected Worker Card
        val selHealth = evaluateWorkerHealthBadge(sel)
        selCard.addView(TextView(activity).apply {
            text = selHealth.label
            setTextColor(Color.parseColor(selHealth.fgHex))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = roundedRect(selHealth.bgHex, dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(6), 0, 0) }
        })

        selCard.addView(TextView(activity).apply {
            text = "📞 ${sel.phone}  •  🏭 ${sel.companyName}\n" +
                "👣 ${sel.shiftSteps} steps  •  🤖 Floor AI: ${sel.aiScore}%  •  ${selProj.calibrationLine}"
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setPadding(0, dp(6), 0, 0)
        })

        // 4 Equal-Height Clean Single-Line Action Buttons
        val selBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(12), 0, 0) }
        }
        fun makeActionBtn(label: String, bgHex: String, onClick: () -> Unit): TextView {
            return TextView(activity).apply {
                text = label
                maxLines = 1
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(6), dp(10), dp(6), dp(10))
                background = roundedRect(bgHex, dp(10))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(3), 0, dp(3), 0)
                }
                setOnClickListener { onClick() }
            }
        }
        selBtnRow.addView(makeActionBtn("🗺️ Maps", "#059669") {
            openCoordinateInGoogleMaps(sel.lastLat, sel.lastLng, "${sel.name} (${selProj.cleanBadge})")
        })
        selBtnRow.addView(makeActionBtn("📞 Call", "#0284C7") {
            val digits = sel.phone.filter { it.isDigit() }
            if (digits.length >= 10) {
                runCatching { activity.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$digits"))) }
            } else {
                Toast.makeText(activity, "Mobile number set nahi hai", Toast.LENGTH_SHORT).show()
            }
        })
        selBtnRow.addView(makeActionBtn("🧠 Teach", "#D97706") {
            showSupervisedAiZoneTeachDialog(sel)
        })
        selBtnRow.addView(makeActionBtn("👤 Profile", "#4F46E5") {
            if (activeTab != "PROFILE") previousTabBeforeProfile = activeTab
            selectedWorker = sel
            isWorkerEditUnlocked = false
            activeTab = "PROFILE"
            renderCurrentTab(preserveScroll = false)
        })
        selCard.addView(selBtnRow)
        body.addView(selCard)

        // Upgraded Live Worker Positions List
        val listCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedRect("#FFFFFF", dp(18), "#E2E8F0", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(12), 0, 0) }
        }
        listCard.addView(TextView(activity).apply {
            text = "👥 Live Team Positions (${filteredProjections.size}) · Tap to Focus on Map"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(6))
        })

        for (p in filteredProjections) {
            val wk = p.worker
            val isSel = wk.deviceId == sel.deviceId
            val wkHealth = evaluateWorkerHealthBadge(wk)
            val healthDot = when (wkHealth.level) {
                "HEALTHY" -> "🟢"
                "CRITICAL" -> "🔴"
                else -> "🟡"
            }
            val itemRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(9), dp(10), dp(9))
                background = roundedRect(
                    if (isSel) "#EEF2FF" else "#F8FAFC",
                    dp(14),
                    if (isSel) "#4F46E5" else "#E2E8F0",
                    dp(if (isSel) 2 else 1)
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(5), 0, 0) }
                setOnClickListener {
                    selectedWorker = wk
                    renderCurrentTab(preserveScroll = true)
                }
            }
            val wkInit = wk.name.split(" ").mapNotNull { it.firstOrNull()?.uppercaseChar() }.take(2).joinToString("").ifBlank { "WK" }
            itemRow.addView(TextView(activity).apply {
                text = wkInit
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                background = roundedRect(p.zoneColorHex, dp(18))
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                    setMargins(0, 0, dp(10), 0)
                }
            })
            val infoCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            infoCol.addView(TextView(activity).apply {
                text = "$healthDot ${wk.name} • ${p.zoneShortTag}"
                setTextColor(Color.parseColor("#0F172A"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                setTypeface(null, Typeface.BOLD)
            })
            infoCol.addView(TextView(activity).apply {
                val seenTxt = wk.lastSeenTime.ifBlank { wk.inTime }
                text = "${formatDistanceReadable(p.effectiveDistM)} (${p.compassDir}) • ${wk.shiftSteps} steps • 🕒 $seenTxt"
                setTextColor(Color.parseColor("#64748B"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
            })
            itemRow.addView(infoCol)
            itemRow.addView(TextView(activity).apply {
                text = "📍"
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
                setPadding(dp(8), dp(6), dp(8), dp(6))
                background = roundedRect("#E0E7FF", dp(10))
                setOnClickListener {
                    openCoordinateInGoogleMaps(wk.lastLat, wk.lastLng, wk.name)
                }
            })
            listCard.addView(itemRow)
        }
        body.addView(listCard)

        val rlCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedRect("#1E1B4B", dp(18), "#4338CA", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(12), 0, 0) }
        }
        rlCard.addView(TextView(activity).apply {
            text = "🏭 ${activeComp.companyName} — Building & Gate Calibration"
            setTextColor(Color.parseColor("#FDE047"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTypeface(null, Typeface.BOLD)
        })
        val floorSqMeters = maxOf(2, topo.coreWorkVoxelCount) * 25
        val gateSqMeters = maxOf(2, topo.gateBufferVoxelCount) * 25
        val roomSqMeters = maxOf(topo.roomVoxelCount, roomCount * 2, 2) * 25
        rlCard.addView(TextView(activity).apply {
            text = String.format(
                Locale.US,
                "• AI Locked Machine Floor Center: %.5f, %.5f\n" +
                    "• Street ➔ Gate Funnel Pin: %.5f, %.5f (Auto-shifted +%.0fm inside shed)\n" +
                    "• 4-Zone Custom Map: 🟢 Floor (~%d sq.m) | 🟠 Gate Funnel (~%d sq.m) | 🛏️ Room (~%d sq.m) | 🟡 Canteen (${blueprint.canteenBreakCells * 25} sq.m)\n" +
                    "• 📡 Borrowed Non-App Crowd Traffic: ~${blueprint.nonAppCrowdPhones} Co-Worker Phones & ${blueprint.fixedInfraBeacons} Fixed Factory Routers Sensed\n" +
                    "• Crowdsourced OSM Shed Polygon: %.0fm Length × %.0fm Width • Auto-Radius: ${blueprint.adaptiveRadiusMeters.toInt()}m (%d%% Confidence)",
                centerLat, centerLng,
                topo.seedLat, topo.seedLng, topo.driftCorrectedMeters,
                floorSqMeters, gateSqMeters, roomSqMeters,
                topo.shedMajorAxisMeters, topo.shedMinorAxisMeters, topo.confidencePct
            )
            setTextColor(Color.parseColor("#E0E7FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setPadding(0, dp(6), 0, 0)
        })
        body.addView(rlCard)
        host.addView(body)
    }

    private fun buildSettingsTab(host: LinearLayout) {
        val fb = FirebaseSyncManager.get(activity)
        val prof = fb.getLocalProfile()
        val cfg = store.getConfig()
        val companies = fb.getAllCompaniesInstant()
        val activeComp = fb.getActiveCompanyProfile()
        val activeSlug = fb.getActiveCompanyFilterSlug()
        val allWorkersCount = fb.getCachedWorkersInstant(applyCompanyFilter = false).size
        val hideGhost = fb.isHideMasterAndGhostDevicesEnabled()
        val liveRules = OutOfBoxTruthEngine.getLiveRules(activity)

        host.addView(
            buildTopHeader(
                "⚙️ Executive Settings & Multi-Company Hub",
                "100+ Company Directory • Per-Unit GPS Command • Zero-APK Live Rules • OTA"
            )
        )

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(22))
        }

        val masterHero = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#1E1B4B"), Color.parseColor("#312E81"))
            ).apply { cornerRadius = dp(18).toFloat() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(12)) }
        }

        val mTop = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val mCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        mCol.addView(TextView(activity).apply {
            text = "👑 ${prof.name.ifBlank { "Master Executive" }}"
            setTextColor(Color.parseColor("#FDE047"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f)
            setTypeface(null, Typeface.BOLD)
        })
        mCol.addView(TextView(activity).apply {
            text = "📞 ${prof.phone.ifBlank { "Tap Edit to set phone" }} • 🏭 ${prof.companyName.ifBlank { "Saboo Silk Mills" }}"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setPadding(0, dp(2), 0, 0)
        })
        mCol.addView(TextView(activity).apply {
            text = "📱 ${prof.deviceModel} • Enterprise Super-Admin"
            setTextColor(Color.parseColor("#C7D2FE"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
            setPadding(0, dp(2), 0, 0)
        })

        val btnEditMaster = TextView(activity).apply {
            text = "✏️ Edit Profile"
            setTextColor(Color.parseColor("#1E1B4B"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = roundedRect("#FDE047", dp(10))
            setOnClickListener {
                SmartOnboardingDialog.showSmartProfileOnboardingIfNeeded(activity, store, forceEdit = true) {
                    renderCurrentTab()
                }
            }
        }
        mTop.addView(mCol)
        mTop.addView(btnEditMaster)
        masterHero.addView(mTop)

        val btnOpenMyProfileCard = TextView(activity).apply {
            text = "👑 Open My Full Profile & Hajri Calendar →"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#022C22"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedRect("#34D399", dp(12), "#10B981", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(12), 0, 0) }
            setOnClickListener { openMyOwnProfile() }
        }
        masterHero.addView(btnOpenMyProfileCard)
        val btnSwitchMyCompanySettings = TextView(activity).apply {
            text = "🔄 Switch My Company (Keep All Earlier Records)"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = roundedRect("#4338CA", dp(12), "#818CF8", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(8), 0, 0) }
            setOnClickListener { openSwitchMyCompanySheet() }
        }
        masterHero.addView(btnSwitchMyCompanySettings)

        val hideToggleBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = roundedRect(
                if (!hideGhost) "#065F46" else "#334155",
                dp(12),
                if (!hideGhost) "#10B981" else "#64748B",
                dp(1)
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(8), 0, 0) }
            setOnClickListener {
                val nextHide = !hideGhost
                fb.setHideMasterAndGhostDevicesEnabled(nextHide)
                lastRenderedSnapshotKey = ""
                renderCurrentTab()
                Toast.makeText(
                    activity,
                    if (nextHide) "🛡️ Aapki profile alag rahegi (Workers & Payroll se separate)"
                    else "✅ Aapki profile ab Workers List, Radar & Payroll mein bhi dikhegi!",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        hideToggleBar.addView(TextView(activity).apply {
            text = if (!hideGhost) "✅ Include Me in Workers & Payroll: ON (Tap to Separate)"
            else "🛡️ Include Me in Workers & Payroll: OFF (Separate · Tap to Include)"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        masterHero.addView(hideToggleBar)
        body.addView(masterHero)

        // V11.34 Global Working-First & Selfie Control Card (Live Firebase Sync)
        val activeGlobalMode = selfieRulesSnapshot.globalMode.ifBlank {
            MachineSelfieManager.getGlobalSelfieMode(activity)
        }
        val selfieRuleCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedRect("#FFFFFF", dp(16), "#CBD5E1", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(12)) }
        }
        selfieRuleCard.addView(TextView(activity).apply {
            text = "🎛️ Working & Selfie Rule Control (Live Sync)"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
            setTypeface(null, Typeface.BOLD)
        })
        selfieRuleCard.addView(TextView(activity).apply {
            text = "Active: ${MachineSelfieManager.getGlobalSelfieModeLabel(activeGlobalMode)}  •  Bina selfie ke bhi worker kaam kar raha hai to live working.... dikhega"
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setPadding(0, dp(3), 0, dp(10))
        })
        val ruleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        listOf(
            Triple("🟢 Optional", MachineSelfieManager.MODE_OPTIONAL, "#059669"),
            Triple("🟡 Pending !", MachineSelfieManager.MODE_PENDING_TAG, "#D97706"),
            Triple("🔴 Strict", MachineSelfieManager.MODE_STRICT, "#DC2626")
        ).forEachIndexed { idx, (label, modeCode, activeHex) ->
            val selected = activeGlobalMode == modeCode
            ruleRow.addView(TextView(activity).apply {
                text = label
                gravity = Gravity.CENTER
                setTextColor(if (selected) Color.WHITE else Color.parseColor("#334155"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(6), dp(9), dp(6), dp(9))
                background = roundedRect(
                    if (selected) activeHex else "#F1F5F9",
                    dp(10),
                    if (selected) activeHex else "#CBD5E1",
                    dp(1)
                )
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) leftMargin = dp(6)
                }
                setOnClickListener {
                    MachineSelfieManager.setGlobalSelfieMode(activity, modeCode) { ok ->
                        selfieRulesSnapshot = selfieRulesSnapshot.copy(globalMode = modeCode)
                        Toast.makeText(
                            activity,
                            if (ok) "Rule Updated: ${MachineSelfieManager.getGlobalSelfieModeLabel(modeCode)}"
                            else "Saved locally (Firebase sync error)",
                            Toast.LENGTH_SHORT
                        ).show()
                        renderCurrentTab(preserveScroll = true)
                    }
                }
            })
        }
        selfieRuleCard.addView(ruleRow)
        body.addView(selfieRuleCard)

        val compHubCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedRect("#FFFFFF", dp(18), "#6366F1", dp(2))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(12)) }
        }
        compHubCard.addView(TextView(activity).apply {
            text = "🏢 Multi-Company Enterprise Hub (Built for 100s of Companies)"
            setTextColor(Color.parseColor("#1E1B4B"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTypeface(null, Typeface.BOLD)
        })
        compHubCard.addView(TextView(activity).apply {
            val activeLabel = if (activeSlug == "__ALL__") "All Companies (${companies.size} Units)" else activeComp.companyName
            text = "Active Scope: $activeLabel • Total Units: ${companies.size} • Total Fleet: $allWorkersCount Workers"
            setTextColor(Color.parseColor("#4F46E5"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(3), 0, dp(10))
        })

        val compScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
        }
        val compPillRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(10))
        }
        val allActive = activeSlug == "__ALL__"
        compPillRow.addView(TextView(activity).apply {
            text = "🌐 All Units (${companies.size})"
            setTextColor(Color.parseColor(if (allActive) "#FFFFFF" else "#1E1B4B"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = roundedRect(if (allActive) "#4F46E5" else "#EEF2FF", dp(14), "#6366F1", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, dp(6), 0) }
            setOnClickListener {
                fb.setActiveCompanyFilterSlug("__ALL__")
            }
        })
        for (c in companies.take(12)) {
            val isSel = activeSlug == c.companySlug
            compPillRow.addView(TextView(activity).apply {
                text = "🏭 ${c.companyName} (${c.workerCount})"
                setTextColor(Color.parseColor(if (isSel) "#FFFFFF" else "#1E1B4B"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(11), dp(6), dp(11), dp(6))
                background = roundedRect(if (isSel) "#059669" else "#F8FAFC", dp(14), "#CBD5E1", dp(1))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, dp(6), 0) }
                setOnClickListener {
                    fb.setActiveCompanyFilterSlug(c.companySlug)
                }
            })
        }
        compScroll.addView(compPillRow)
        compHubCard.addView(compScroll)

        val compBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnDir = TextView(activity).apply {
            text = "📂 Search 100+ Companies"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), dp(9), dp(8), dp(9))
            background = roundedRect("#4F46E5", dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.15f).apply {
                setMargins(0, 0, dp(4), 0)
            }
            setOnClickListener { showMultiCompanyDirectoryDialog() }
        }
        val btnNewComp = TextView(activity).apply {
            text = "➕ Add New Company"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), dp(9), dp(8), dp(9))
            background = roundedRect("#059669", dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(4), 0, 0, 0)
            }
            setOnClickListener { showCreateOrEditCompanyDialog(null) }
        }
        compBtnRow.addView(btnDir)
        compBtnRow.addView(btnNewComp)
        compHubCard.addView(compBtnRow)
        body.addView(compHubCard)

        val gpsCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedRect("#FFFFFF", dp(18), "#E2E8F0", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(12)) }
        }
        gpsCard.addView(TextView(activity).apply {
            text = "📍 ${activeComp.companyName} — GPS & Geofence Command"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTypeface(null, Typeface.BOLD)
        })
        val displayLat = if (cfg.isSet) cfg.lat else activeComp.lat
        val displayLng = if (cfg.isSet) cfg.lng else activeComp.lng
        gpsCard.addView(TextView(activity).apply {
            text = String.format(
                Locale.US,
                "Locked Center: %.5f, %.5f • Radius: %dm • Start Dwell: %dm",
                displayLat, displayLng, cfg.radiusMeters.toInt(), cfg.dwellMinutes
            )
            setTextColor(Color.parseColor("#047857"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(3), 0, dp(10))
        })

        val gpsBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(8)) }
        }
        val btnLockLive = TextView(activity).apply {
            text = "📍 Lock Live GPS"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(6), dp(9), dp(6), dp(9))
            background = roundedRect("#059669", dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, dp(3), 0)
            }
            setOnClickListener { onLockGps() }
        }
        val btnManualGps = TextView(activity).apply {
            text = "🧭 Manual Lat/Lng"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(6), dp(9), dp(6), dp(9))
            background = roundedRect("#0284C7", dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(3), 0, dp(3), 0)
            }
            setOnClickListener { onSetLatLng() }
        }
        val btnPushFleet = TextView(activity).apply {
            text = "📡 Push to Workers"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(6), dp(9), dp(6), dp(9))
            background = roundedRect("#D97706", dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.05f).apply {
                setMargins(dp(3), 0, 0, 0)
            }
            setOnClickListener { showFleetReferencePushDialog() }
        }
        gpsBtnRow.addView(btnLockLive)
        gpsBtnRow.addView(btnManualGps)
        gpsBtnRow.addView(btnPushFleet)
        gpsCard.addView(gpsBtnRow)

        gpsCard.addView(
            buildExecutiveSettingRow(
                icon = "🛡️",
                iconBgHex = "#ECFDF5",
                title = "Geofence Radius, Dwell & Weekly Off Rules",
                subtitle = "Radius: ${cfg.radiusMeters.toInt()}m • Arrival Dwell: ${cfg.dwellMinutes}m • Exit-Stop Active",
                onClick = { onOpenGeofenceRules() }
            )
        )
        body.addView(gpsCard)

        val aiSectionCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(10))
            background = roundedRect("#FFFFFF", dp(18), "#E2E8F0", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(12)) }
        }
        aiSectionCard.addView(TextView(activity).apply {
            text = "🧠 Out-of-the-Box Truth Engine & 12-Hour Shift Rules"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(8))
        })
        aiSectionCard.addView(
            buildExecutiveSettingRow(
                icon = "⚡",
                iconBgHex = "#FEF3C7",
                title = "Live Engine Rules (Zero-APK Instant Hot-Update)",
                subtitle = "Last-${liveRules.finalCommitRemainingMins}m Lock • ${liveRules.protectedFoodBreakMins}m Food Break • Min ${liveRules.minDoubleDutySteps} Steps PP",
                onClick = { showLiveEngineRulesDialog() }
            )
        )
        aiSectionCard.addView(
            buildExecutiveSettingRow(
                icon = "🏠",
                iconBgHex = "#E0F2FE",
                title = "Company Room Resident Shield & Sleeping Pin",
                subtitle = CompanyRoomGuard.modeDisplayName(activity),
                onClick = { onOpenRoomGuard() }
            )
        )
        aiSectionCard.addView(
            buildExecutiveSettingRow(
                icon = "🔬",
                iconBgHex = "#F3E8FF",
                title = "Run Live 10-Sensor & Silicon Step-Hub Diagnostic",
                subtitle = "Inspect physical step cadence, Wi-Fi Wall-Shadow & Work vs Room score",
                onClick = { onRunHabitAiDiag() }
            )
        )
        body.addView(aiSectionCard)

        val cloudCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(10))
            background = roundedRect("#FFFFFF", dp(18), "#E2E8F0", dp(1))
        }
        cloudCard.addView(TextView(activity).apply {
            text = "☁️ Cloud Sync, Worker Onboarding & OTA System"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(8))
        })
        cloudCard.addView(
            buildExecutiveSettingRow(
                icon = "📤",
                iconBgHex = "#ECFDF5",
                title = "Share Worker APK & Company Invite via WhatsApp",
                subtitle = "Send AutoHajriPro_Worker.apk link for ${activeComp.companyName}",
                onClick = { shareWorkerApkLink() }
            )
        )
        cloudCard.addView(
            buildExecutiveSettingRow(
                icon = "☁️",
                iconBgHex = "#EEF2FF",
                title = "Force Sync Firebase Realtime DB & Local Vault",
                subtitle = "Project: auto-hajri-default-rtdb + /meta/companies + AutoHajriVault",
                onClick = {
                    fb.syncAllLocalRecords()
                    PermanentHajriVault.backupAsync(activity)
                    refreshFirebaseData(showToast = true)
                }
            )
        )
        cloudCard.addView(
            buildExecutiveSettingRow(
                icon = "🔄",
                iconBgHex = "#FEF3C7",
                title = "Check for App Update (v${BuildConfig.VERSION_NAME})",
                subtitle = "2020–2061 Permanent Signing Key • In-App 0%–100% Live OTA",
                onClick = { onCheckOtaUpdate() }
            )
        )
        cloudCard.addView(
            buildExecutiveSettingRow(
                icon = "📅",
                iconBgHex = "#FFE4E6",
                title = "Switch to Compact 3-Row Pop-Up Calendar Card",
                subtitle = "View your personal 3×11 floating attendance card",
                onClick = { onSwitchToCalendarPopup() }
            )
        )
        body.addView(cloudCard)
        host.addView(body)
    }

    private fun buildExecutiveSettingRow(
        icon: String,
        iconBgHex: String,
        title: String,
        subtitle: String,
        onClick: () -> Unit
    ): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = roundedRect("#F8FAFC", dp(14), "#E2E8F0", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(6)) }
            setOnClickListener { onClick() }
        }
        val iconBox = TextView(activity).apply {
            text = icon
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            background = roundedRect(iconBgHex, dp(10))
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                setMargins(0, 0, dp(10), 0)
            }
        }
        val textCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(activity).apply {
            text = title
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTypeface(null, Typeface.BOLD)
        })
        textCol.addView(TextView(activity).apply {
            text = subtitle
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
        })
        row.addView(iconBox)
        row.addView(textCol)
        row.addView(TextView(activity).apply {
            text = "›"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            setTypeface(null, Typeface.BOLD)
        })
        return row
    }

    private fun showMultiCompanyDirectoryDialog() {
        val fb = FirebaseSyncManager.get(activity)
        val companies = fb.getAllCompaniesInstant()
        val activeSlug = fb.getActiveCompanyFilterSlug()
        val allWorkersCount = fb.getCachedWorkersInstant(applyCompanyFilter = false).size

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }

        val etSearch = EditText(activity).apply {
            hint = "🔍 Search ${companies.size} companies / units..."
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedRect("#F1F5F9", dp(12), "#CBD5E1", dp(1))
        }
        root.addView(etSearch)

        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(340)
            ).apply { setMargins(0, dp(10), 0, 0) }
        }
        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listContainer)
        root.addView(scroll)

        var dialogRef: AlertDialog? = null

        fun populateCompanyRows(query: String) {
            listContainer.removeAllViews()
            val q = query.trim().lowercase(Locale.US)

            if (q.isEmpty() || "all companies".contains(q)) {
                val isAllSelected = activeSlug == "__ALL__"
                val allRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = roundedRect(
                        if (isAllSelected) "#EEF2FF" else "#F8FAFC",
                        dp(12),
                        if (isAllSelected) "#4F46E5" else "#E2E8F0",
                        dp(if (isAllSelected) 2 else 1)
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(0, 0, 0, dp(6)) }
                    setOnClickListener {
                        fb.setActiveCompanyFilterSlug("__ALL__")
                        dialogRef?.dismiss()
                    }
                }
                allRow.addView(TextView(activity).apply {
                    text = "🌐 All Companies Overview (${companies.size} Units • $allWorkersCount Workers)"
                    setTextColor(Color.parseColor("#1E1B4B"))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                    setTypeface(null, Typeface.BOLD)
                })
                allRow.addView(TextView(activity).apply {
                    text = "View enterprise-wide totals across every factory unit"
                    setTextColor(Color.parseColor("#64748B"))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
                })
                listContainer.addView(allRow)
            }

            val matches = companies.filter {
                q.isEmpty() || it.companyName.lowercase(Locale.US).contains(q) ||
                    it.branchUnit.lowercase(Locale.US).contains(q)
            }

            for (comp in matches) {
                val isSel = activeSlug == comp.companySlug
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = roundedRect(
                        if (isSel) "#ECFDF5" else "#FFFFFF",
                        dp(12),
                        if (isSel) "#059669" else "#E2E8F0",
                        dp(if (isSel) 2 else 1)
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(0, 0, 0, dp(6)) }
                    setOnClickListener {
                        fb.setActiveCompanyFilterSlug(comp.companySlug)
                        Toast.makeText(activity, "Switched to ${comp.companyName}", Toast.LENGTH_SHORT).show()
                        dialogRef?.dismiss()
                    }
                }
                val col = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(TextView(activity).apply {
                    text = "🏭 ${comp.companyName}${if (isSel) "  [ACTIVE ✓]" else ""}"
                    setTextColor(Color.parseColor("#0F172A"))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                    setTypeface(null, Typeface.BOLD)
                })
                col.addView(TextView(activity).apply {
                    text = "👥 ${comp.workerCount} Workers • 🟢 ${comp.presentCount} Present • ⏳ ${comp.workingCount} Working"
                    setTextColor(Color.parseColor("#047857"))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
                    setTypeface(null, Typeface.BOLD)
                })
                col.addView(TextView(activity).apply {
                    text = String.format(
                        Locale.US,
                        "📍 %.5f, %.5f • Radius: %dm • %s",
                        comp.lat, comp.lng, comp.radiusMeters.toInt(), comp.branchUnit
                    )
                    setTextColor(Color.parseColor("#64748B"))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9.5f)
                })
                row.addView(col)

                val btnEdit = TextView(activity).apply {
                    text = "✏️"
                    setTextColor(Color.parseColor("#4F46E5"))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                    setTypeface(null, Typeface.BOLD)
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    background = roundedRect("#EEF2FF", dp(8))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(dp(4), 0, dp(4), 0) }
                    setOnClickListener {
                        dialogRef?.dismiss()
                        showCreateOrEditCompanyDialog(comp)
                    }
                }
                row.addView(btnEdit)

                if (companies.size > 1) {
                    val btnDel = TextView(activity).apply {
                        text = "🗑️"
                        setTextColor(Color.parseColor("#BE123C"))
                        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                        setTypeface(null, Typeface.BOLD)
                        setPadding(dp(8), dp(6), dp(8), dp(6))
                        background = roundedRect("#FFF1F2", dp(8))
                        setOnClickListener {
                            val fallbackComp = companies.firstOrNull { it.companySlug != comp.companySlug }?.companyName ?: "Saboo Silk Mills"
                            val warnMsg = if (comp.workerCount > 0) {
                                "${comp.companyName} mein ${comp.workerCount} workers hain. Delete karne par unhe '$fallbackComp' mein move kar diya jayega aur sabhi purane Hajri records safe rahenge."
                            } else {
                                "${comp.companyName} (0 workers) ko permanently delete karein? Purane records par koi asar nahi padega."
                            }
                            AlertDialog.Builder(activity)
                                .setTitle("🗑️ Delete ${comp.companyName}?")
                                .setMessage(warnMsg)
                                .setPositiveButton("Delete Company") { _, _ ->
                                    fb.deleteCompanyFromRegistry(
                                        companySlug = comp.companySlug,
                                        reassignWorkersToCompany = if (comp.workerCount > 0) fallbackComp else null
                                    ) { ok ->
                                        Toast.makeText(
                                            activity,
                                            if (ok) "🗑️ ${comp.companyName} deleted!" else "Firebase delete error",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                        dialogRef?.dismiss()
                                        refreshFirebaseData()
                                    }
                                }
                                .setNegativeButton("Cancel", null)
                                .show()
                        }
                    }
                    row.addView(btnDel)
                }
                listContainer.addView(row)
            }
        }

        populateCompanyRows("")
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                populateCompanyRows(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        dialogRef = AlertDialog.Builder(activity)
            .setTitle("🏢 Multi-Company Enterprise Directory")
            .setView(root)
            .setPositiveButton("➕ New Company / Unit") { _, _ ->
                showCreateOrEditCompanyDialog(null)
            }
            .setNegativeButton("Close", null)
            .create()
        dialogRef.show()
    }

    private fun showCreateOrEditCompanyDialog(existing: CompanyEnterpriseProfile?) {
        val fb = FirebaseSyncManager.get(activity)
        val cfg = store.getConfig()
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        val etName = EditText(activity).apply {
            hint = "Company / Mill Name (e.g. Saboo Silk Mills Unit 2)"
            setText(existing?.companyName ?: "")
        }
        val etBranch = EditText(activity).apply {
            hint = "Branch / Area / Division (e.g. GIDC Sachin • Weaving)"
            setText(existing?.branchUnit ?: "Main Factory Unit")
        }
        val defaultLat = existing?.lat ?: (if (cfg.isSet) cfg.lat else 21.397224)
        val defaultLng = existing?.lng ?: (if (cfg.isSet) cfg.lng else 72.937668)
        val etLat = EditText(activity).apply {
            hint = "Factory GPS Latitude"
            setText(String.format(Locale.US, "%.6f", defaultLat))
        }
        val etLng = EditText(activity).apply {
            hint = "Factory GPS Longitude"
            setText(String.format(Locale.US, "%.6f", defaultLng))
        }
        val etRadius = EditText(activity).apply {
            hint = "Geofence Radius Meters (Default 150)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText((existing?.radiusMeters?.toInt() ?: 150).toString())
        }
        val etDwell = EditText(activity).apply {
            hint = "Start Dwell Minutes (Default 15)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText((existing?.dwellMinutes ?: 15).toString())
        }

        layout.addView(TextView(activity).apply { text = "Company / Factory Name:"; textSize = 11f })
        layout.addView(etName)
        layout.addView(TextView(activity).apply { text = "Unit / Branch Description:"; textSize = 11f })
        layout.addView(etBranch)
        layout.addView(TextView(activity).apply { text = "Factory GPS Latitude & Longitude:"; textSize = 11f })
        layout.addView(etLat)
        layout.addView(etLng)
        layout.addView(TextView(activity).apply { text = "Geofence Radius (Meters) & Dwell (Mins):"; textSize = 11f })
        layout.addView(etRadius)
        layout.addView(etDwell)

        AlertDialog.Builder(activity)
            .setTitle(if (existing == null) "➕ Add New Company / Factory Unit" else "✏️ Edit ${existing.companyName}")
            .setView(layout)
            .setPositiveButton("Save Company to Cloud") { _, _ ->
                val name = etName.text.toString().trim()
                if (name.isBlank()) {
                    Toast.makeText(activity, "Company ka naam zaroor daalein", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val lat = etLat.text.toString().trim().toDoubleOrNull() ?: defaultLat
                val lng = etLng.text.toString().trim().toDoubleOrNull() ?: defaultLng
                val rad = etRadius.text.toString().trim().toFloatOrNull() ?: 150f
                val dw = etDwell.text.toString().trim().toIntOrNull() ?: 15
                fb.saveOrUpdateCompanyInRegistry(
                    companyName = name,
                    branchUnit = etBranch.text.toString().trim(),
                    lat = lat,
                    lng = lng,
                    radiusMeters = rad,
                    dwellMinutes = dw,
                    setAsActiveFilter = true
                ) { ok ->
                    Toast.makeText(
                        activity,
                        if (ok) "Company '$name' saved & synced to Firebase!" else "Saved locally",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showReassignWorkerCompanyDialog(w: FirebaseWorkerNode) {
        val fb = FirebaseSyncManager.get(activity)
        val companies = fb.getAllCompaniesInstant()
        val names = companies.map { "🏭 ${it.companyName} (${it.workerCount} workers)" } + listOf("➕ Type a New Company Name...")

        AlertDialog.Builder(activity)
            .setTitle("🏢 Move ${w.name} to Company")
            .setItems(names.toTypedArray()) { _, which ->
                if (which < companies.size) {
                    val chosen = companies[which]
                    fb.reassignWorkerCompany(w.deviceId, chosen.companyName, pushCompanyGpsSeed = true) { ok ->
                        Toast.makeText(
                            activity,
                            if (ok) "${w.name} moved to ${chosen.companyName} (+ GPS Seed Pushed)!" else "Sync error",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } else {
                    val et = EditText(activity).apply {
                        hint = "Enter New Company / Unit Name"
                        setText(w.companyName)
                    }
                    AlertDialog.Builder(activity)
                        .setTitle("➕ Move ${w.name} to New Company")
                        .setView(et)
                        .setPositiveButton("Save & Move") { _, _ ->
                            val newComp = et.text.toString().trim()
                            if (newComp.isNotBlank()) {
                                val cfg = store.getConfig()
                                fb.saveOrUpdateCompanyInRegistry(newComp, "Main Unit", cfg.lat, cfg.lng, cfg.radiusMeters, cfg.dwellMinutes)
                                fb.reassignWorkerCompany(w.deviceId, newComp, pushCompanyGpsSeed = true) { _ ->
                                    Toast.makeText(activity, "${w.name} moved to $newComp!", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }


    private fun showSupervisedAiZoneTeachDialog(w: FirebaseWorkerNode) {
        val options = arrayOf(
            "🟠 Worker is in Company Room / Off-Duty (Move Out of Floor Circle & Lock Room AI)",
            "🔴 Worker is Outside Company (Move to Outside Perimeter Ring)",
            "🟢 Worker is Actively Working on Machine Floor (Restore Floor Zone)"
        )
        val zoneCodes = arrayOf("ROOM", "OUTSIDE", "FLOOR")
        AlertDialog.Builder(activity)
            .setTitle("🧠 Teach AI True Location for ${w.name}")
            .setItems(options) { _, which ->
                val chosenZone = zoneCodes[which]
                FirebaseSyncManager.get(activity).teachAiWorkerZoneOverride(w.deviceId, chosenZone) { ok ->
                    Toast.makeText(
                        activity,
                        if (ok) "🧠 AI Learned: ${w.name} is now locked in $chosenZone zone!" else "Updated locally",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDeleteWorkerNodeDialog(w: FirebaseWorkerNode) {
        AlertDialog.Builder(activity)
            .setTitle("🗑️ Remove Device (${w.name})")
            .setMessage("Kya aap '${w.name}' (${w.deviceModel}) ko Firebase worker directory se hatana chahte hain?\n\n(Agar yeh purana test phone ya duplicate device hai toh Remove dabayein)")
            .setPositiveButton("Remove from Firebase") { _, _ ->
                FirebaseSyncManager.get(activity).deleteWorkerNodeFromFirebase(w.deviceId) { ok ->
                    Toast.makeText(
                        activity,
                        if (ok) "Removed ${w.name} from Firebase!" else "Could not remove",
                        Toast.LENGTH_SHORT
                    ).show()
                    activeTab = "WORKERS"
                    renderCurrentTab()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun buildTopHeader(title: String, subtitle: String): View {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setBackgroundColor(Color.parseColor("#1E1B4B"))
            addView(TextView(activity).apply {
                text = title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
                setTypeface(null, Typeface.BOLD)
            })
            addView(TextView(activity).apply {
                text = subtitle
                setTextColor(Color.parseColor("#C7D2FE"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            })
        }
    }

    private fun openMasterFullPhotoControl(
        deviceId: String,
        workerName: String,
        dateStr: String,
        currentRec: HajriRecord?,
        fallbackInTime: String
    ) {
        MachineSelfieManager.showRemoteWorkerSelfieWindow(
            context = activity,
            workerDeviceId = deviceId,
            workerName = workerName,
            dateStr = dateStr,
            onApplyAttendanceStatus = { chosen ->
                FirebaseSyncManager.get(activity).overrideRemoteWorkerDateRecord(
                    targetDeviceId = deviceId,
                    dateStr = dateStr,
                    newStatus = chosen,
                    existingInTime = currentRec?.dayTime?.ifBlank { fallbackInTime } ?: fallbackInTime
                ) { ok ->
                    Toast.makeText(
                        activity,
                        if (ok) "Updated $dateStr to $chosen for $workerName!" else "Firebase sync error",
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshFirebaseData()
                }
            },
            onPhotoMutated = { refreshFirebaseData() }
        )
    }

    private fun showMasterOverrideDateDialog(w: FirebaseWorkerNode, dateStr: String, currentRec: HajriRecord?) {
        val curLabel = currentRec?.status ?: "EMPTY"

        fun applyStatus(chosen: String) {
            FirebaseSyncManager.get(activity).overrideRemoteWorkerDateRecord(
                targetDeviceId = w.deviceId,
                dateStr = dateStr,
                newStatus = chosen,
                existingInTime = currentRec?.dayTime?.ifBlank { w.inTime } ?: w.inTime
            ) { ok ->
                Toast.makeText(
                    activity,
                    if (ok) "Updated $dateStr to $chosen for ${w.name}!" else "Firebase sync error",
                    Toast.LENGTH_SHORT
                ).show()
                refreshFirebaseData()
            }
        }
        MasterSheetUi.showOptionsSheet(
            activity = activity,
            title = "Edit Hajri · ${w.name}",
            subtitle = "$dateStr  •  Current status: $curLabel",
            options = listOf(
                MasterSheetUi.SheetOption("📷", "Photo Control (Zoom / Delete / Request)", "View selfies, approve/reject, or request fresh selfie", "#FAF5FF", "#7E22CE") {
                    openMasterFullPhotoControl(w.deviceId, w.name, dateStr, currentRec, w.inTime)
                },
                run {
                    val curOv = selfieRulesSnapshot.overrides[w.deviceId]
                        ?: MachineSelfieManager.getLocalWorkerOverride(activity, w.deviceId)
                    val isForced = curOv.forceWorkingDate == dateStr
                    MasterSheetUi.SheetOption(
                        if (isForced) "⏹" else "▶",
                        if (isForced) "Stop Live Working ($dateStr)" else "Force Live Working (No Selfie Needed)",
                        if (isForced) "Stop animated working.... on ${w.name}'s card" else "Show live Power Loom + working.... immediately",
                        if (isForced) "#FEF3C7" else "#ECFDF5",
                        if (isForced) "#B45309" else "#059669"
                    ) {
                        val nextOv = if (isForced) curOv.copy(forceWorkingDate = "", forceStopDate = dateStr)
                        else curOv.copy(forceWorkingDate = dateStr, forceStopDate = "")
                        MachineSelfieManager.saveWorkerSelfieOverride(activity, w.deviceId, nextOv) { ok ->
                            val updatedMap = selfieRulesSnapshot.overrides.toMutableMap()
                            updatedMap[w.deviceId] = nextOv
                            selfieRulesSnapshot = selfieRulesSnapshot.copy(overrides = updatedMap)
                            Toast.makeText(
                                activity,
                                if (ok) {
                                    if (nextOv.forceWorkingDate == dateStr) "▶ ${w.name} live working ON!"
                                    else "⏹ ${w.name} live working STOPPED!"
                                } else "Firebase sync error",
                                Toast.LENGTH_SHORT
                            ).show()
                            renderCurrentTab(preserveScroll = true)
                        }
                    }
                },
                run {
                    val curOv = selfieRulesSnapshot.overrides[w.deviceId]
                        ?: MachineSelfieManager.getLocalWorkerOverride(activity, w.deviceId)
                    val nextPol = MachineSelfieManager.nextWorkerPolicy(curOv.selfiePolicy)
                    MasterSheetUi.SheetOption(
                        "🎛️",
                        "Selfie Policy: ${MachineSelfieManager.getWorkerPolicyLabel(curOv.selfiePolicy)}",
                        "Tap to switch -> ${MachineSelfieManager.getWorkerPolicyLabel(nextPol)}",
                        "#F0F9FF",
                        "#0369A1"
                    ) {
                        val nextOv = curOv.copy(selfiePolicy = nextPol)
                        MachineSelfieManager.saveWorkerSelfieOverride(activity, w.deviceId, nextOv) { ok ->
                            val updatedMap = selfieRulesSnapshot.overrides.toMutableMap()
                            updatedMap[w.deviceId] = nextOv
                            selfieRulesSnapshot = selfieRulesSnapshot.copy(overrides = updatedMap)
                            Toast.makeText(
                                activity,
                                if (ok) "${w.name} -> ${MachineSelfieManager.getWorkerPolicyLabel(nextPol)}"
                                else "Firebase sync error",
                                Toast.LENGTH_SHORT
                            ).show()
                            renderCurrentTab(preserveScroll = true)
                        }
                    }
                },
                MasterSheetUi.SheetOption("P", "Single P — Day Shift", "1 Hajri (08:00 AM – 08:00 PM)", "#ECFDF5", "#047857") { applyStatus("PRESENT_DAY") },
                MasterSheetUi.SheetOption("🌙", "Single P — Night Shift", "1 Hajri (08:00 PM – 08:00 AM)", "#EEF2FF", "#3730A3") { applyStatus("PRESENT_NIGHT") },
                MasterSheetUi.SheetOption("PP", "Double Duty — Day + Night", "2 Hajri Units (24H Shift)", "#E0F2FE", "#0369A1") { applyStatus("DOUBLE") },
                MasterSheetUi.SheetOption("P⇄", "Shift Change", "1 Hajri (Day ⇄ Night transition)", "#FEF3C7", "#B45309") { applyStatus("SHIFT_CHANGE") },
                MasterSheetUi.SheetOption("A", "Mark Absent", "0 Hajri Units", "#FFF1F2", "#BE123C") { applyStatus("ABSENT") },
                MasterSheetUi.SheetOption("🗑️", "Clear / Delete Record", "Remove attendance entry for $dateStr", "#F1F5F9", "#475569") { applyStatus("CLEAR") }
            )
        )
    }

    private fun showRemoteWorkerAllSystemsDialog(w: FirebaseWorkerNode) {
        val roomModeNames = arrayOf(
            "0: Auto AI Detect (Step-Hub + Radio Wall-Shadow)",
            "1: Company Room Resident — Day Shift Only (Block Night Room Sleep)",
            "2: Company Room Resident — Night Shift Only (Block Day Room Sleep)",
            "3: Normal Commuter (Lives Outside Company)"
        )
        var selectedRoomMode = w.roomMode.coerceIn(0, 3)
        var lockCurrentAsRoomPin = false
        var freezeWorkerSettings = w.workerSettingsLockedByMaster

        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }

        val tvRoomMode = TextView(activity).apply {
            text = "🏠 Room Mode: ${roomModeNames[selectedRoomMode]} (Tap to Change)"
            setTextColor(Color.parseColor("#1E1B4B"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = roundedRect("#EEF2FF", dp(10), "#4F46E5", dp(1))
            setOnClickListener {
                selectedRoomMode = (selectedRoomMode + 1) % roomModeNames.size
                text = "🏠 Room Mode: ${roomModeNames[selectedRoomMode]} (Tap to Change)"
            }
        }
        layout.addView(tvRoomMode)

        val tvLockRoomSpot = TextView(activity).apply {
            val coords = if (w.lastLat != 0.0) String.format(Locale.US, "%.5f, %.5f", w.lastLat, w.lastLng) else "No GPS"
            text = "🛏️ Lock Worker's Current Spot ($coords) as Sleeping Room Pin: OFF (Tap to Toggle)"
            setTextColor(Color.parseColor("#92400E"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = roundedRect("#FEF3C7", dp(10), "#D97706", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(8), 0, 0) }
            setOnClickListener {
                lockCurrentAsRoomPin = !lockCurrentAsRoomPin
                text = "🛏️ Lock Worker's Current Spot ($coords) as Sleeping Room Pin: ${if (lockCurrentAsRoomPin) "ON ✓" else "OFF"}"
            }
        }
        layout.addView(tvLockRoomSpot)

        val tvFreezeWorker = TextView(activity).apply {
            text = "🔐 Lock Settings on Worker's Phone (Prevent Worker Edit): ${if (freezeWorkerSettings) "ON ✓" else "OFF"} (Tap)"
            setTextColor(Color.parseColor(if (freezeWorkerSettings) "#047857" else "#334155"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = roundedRect(if (freezeWorkerSettings) "#ECFDF5" else "#F1F5F9", dp(10), "#94A3B8", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(8), 0, dp(8)) }
            setOnClickListener {
                freezeWorkerSettings = !freezeWorkerSettings
                text = "🔐 Lock Settings on Worker's Phone (Prevent Worker Edit): ${if (freezeWorkerSettings) "ON ✓" else "OFF"} (Tap)"
            }
        }
        layout.addView(tvFreezeWorker)

        val etRadius = EditText(activity).apply {
            hint = "Geofence Radius Meters (Default 150)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(w.dutyRadiusMeters.toInt().coerceAtLeast(150).toString())
        }
        val etDwell = EditText(activity).apply {
            hint = "Initial Start Dwell Minutes (Default 15)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(w.dwellMinutes.coerceAtLeast(15).toString())
        }
        layout.addView(TextView(activity).apply { text = "Geofence Radius (Meters):"; textSize = 11f })
        layout.addView(etRadius)
        layout.addView(TextView(activity).apply { text = "Initial Arrival Dwell (Minutes):"; textSize = 11f })
        layout.addView(etDwell)

        AlertDialog.Builder(activity)
            .setTitle("⚙️ All Worker Systems: ${w.name}")
            .setView(layout)
            .setPositiveButton("Save & Push to Worker Phone") { _, _ ->
                val rad = etRadius.text.toString().toFloatOrNull()?.coerceIn(60f, 500f) ?: 150f
                val dw = etDwell.text.toString().toIntOrNull()?.coerceIn(5, 60) ?: 15
                FirebaseSyncManager.get(activity).pushRemoteWorkerSystemSettings(
                    targetDeviceId = w.deviceId,
                    roomMode = selectedRoomMode,
                    lockCurrentSpotAsRoomPin = lockCurrentAsRoomPin,
                    workerLiveLat = w.lastLat,
                    workerLiveLng = w.lastLng,
                    radiusMeters = rad,
                    dwellMinutes = dw,
                    weekOffDay = w.weekOffDay,
                    freezeWorkerEdit = freezeWorkerSettings
                ) { ok ->
                    Toast.makeText(
                        activity,
                        if (ok) "All system settings pushed to ${w.name}'s phone!" else "Firebase sync error",
                        Toast.LENGTH_LONG
                    ).show()
                    refreshFirebaseData()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRemoteWorkerReferenceLockDialog(w: FirebaseWorkerNode) {
        val cfg = store.getConfig()
        val activeComp = FirebaseSyncManager.get(activity).getActiveCompanyProfile()
        val hasWorkerLive = w.lastLat != 0.0 && w.lastLng != 0.0
        val workerLiveStr = if (hasWorkerLive) {
            String.format(Locale.US, "%.5f, %.5f", w.lastLat, w.lastLng)
        } else "Not reported yet"
        val compLat = if (cfg.isSet) cfg.lat else activeComp.lat
        val compLng = if (cfg.isSet) cfg.lng else activeComp.lng
        val masterCfgStr = String.format(Locale.US, "%.5f, %.5f", compLat, compLng)

        val options = arrayOf(
            "📍 Use Worker's Current Live GPS ($workerLiveStr) as Reference",
            "🏭 Push ${activeComp.companyName} GPS ($masterCfgStr) as Reference",
            "🧭 Enter Custom Google Maps Lat / Lng Reference"
        )

        AlertDialog.Builder(activity)
            .setTitle("📍 Set Reference GPS for ${w.name}")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        if (!hasWorkerLive) {
                            Toast.makeText(activity, "Worker live GPS abhi nahi aaya; Company GPS ya Custom Lat/Lng chunein", Toast.LENGTH_LONG).show()
                        } else {
                            FirebaseSyncManager.get(activity).pushRemoteReferenceLocationForWorker(
                                w.deviceId, w.lastLat, w.lastLng, w.dutyRadiusMeters.coerceAtLeast(150f)
                            ) { ok ->
                                Toast.makeText(
                                    activity,
                                    if (ok) "Reference GPS locked for ${w.name}! AI Sensor Learning started." else "Firebase sync error",
                                    Toast.LENGTH_LONG
                                ).show()
                                refreshFirebaseData()
                            }
                        }
                    }
                    1 -> {
                        FirebaseSyncManager.get(activity).pushRemoteReferenceLocationForWorker(
                            w.deviceId, compLat, compLng, activeComp.radiusMeters
                        ) { ok ->
                            Toast.makeText(
                                activity,
                                if (ok) "${activeComp.companyName} Reference GPS pushed to ${w.name}!" else "Firebase sync error",
                                Toast.LENGTH_LONG
                            ).show()
                            refreshFirebaseData()
                        }
                    }
                    2 -> showCustomReferenceLatLngDialog(w)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showCustomReferenceLatLngDialog(w: FirebaseWorkerNode) {
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }
        val defaultLat = if (w.lastLat != 0.0) w.lastLat else store.getConfig().lat
        val defaultLng = if (w.lastLng != 0.0) w.lastLng else store.getConfig().lng
        val etLat = EditText(activity).apply {
            hint = "Latitude (e.g. 21.39701)"
            setText(if (defaultLat != 0.0) defaultLat.toString() else "")
        }
        val etLng = EditText(activity).apply {
            hint = "Longitude (e.g. 72.93793)"
            setText(if (defaultLng != 0.0) defaultLng.toString() else "")
        }
        val etRad = EditText(activity).apply {
            hint = "Reference Radius in Meters (Default 150)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(w.dutyRadiusMeters.toInt().coerceAtLeast(150).toString())
        }
        layout.addView(etLat)
        layout.addView(etLng)
        layout.addView(etRad)

        AlertDialog.Builder(activity)
            .setTitle("🧭 Custom Reference Seed for ${w.name}")
            .setMessage("Yeh coordinate starting reference banega; iske aas-paas AI + Sensors khud exact work floor seekhenge:")
            .setView(layout)
            .setPositiveButton("Push Reference Seed") { _, _ ->
                val lat = etLat.text.toString().trim().toDoubleOrNull()
                val lng = etLng.text.toString().trim().toDoubleOrNull()
                val rad = etRad.text.toString().trim().toFloatOrNull() ?: 150f
                if (lat != null && lng != null && lat != 0.0 && lng != 0.0) {
                    FirebaseSyncManager.get(activity).pushRemoteReferenceLocationForWorker(
                        w.deviceId, lat, lng, rad.coerceIn(60f, 500f)
                    ) { ok ->
                        Toast.makeText(
                            activity,
                            if (ok) "Custom Reference GPS pushed to ${w.name}!" else "Failed to push reference",
                            Toast.LENGTH_LONG
                        ).show()
                        refreshFirebaseData()
                    }
                } else {
                    Toast.makeText(activity, "Valid Latitude aur Longitude daalein", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showFleetReferencePushDialog() {
        val fb = FirebaseSyncManager.get(activity)
        val activeComp = fb.getActiveCompanyProfile()
        val cfg = store.getConfig()
        val pushLat = if (cfg.isSet) cfg.lat else activeComp.lat
        val pushLng = if (cfg.isSet) cfg.lng else activeComp.lng
        val pushRad = if (cfg.isSet) cfg.radiusMeters else activeComp.radiusMeters
        val activeSlug = fb.getActiveCompanyFilterSlug()
        val scopeLabel = if (activeSlug == "__ALL__") "ALL Companies" else activeComp.companyName

        AlertDialog.Builder(activity)
            .setTitle("📡 Push Reference GPS to $scopeLabel")
            .setMessage(
                String.format(
                    Locale.US,
                    "Kya aap Reference Location (%.5f, %.5f · %dm) '%s' ke sabhi workers ke phone par bhejna chahte hain?\n\n• Workers ko koi setting nahi karni padegi.\n• AI + Silicon Step-Hub is reference ke aas-paas exact machine floor khud map karenge.",
                    pushLat, pushLng, pushRad.toInt(), scopeLabel
                )
            )
            .setPositiveButton("Push Reference GPS") { _, _ ->
                fb.broadcastFleetReferenceLocationToAllWorkers(
                    pushLat, pushLng, pushRad, activeSlug
                ) { ok ->
                    Toast.makeText(
                        activity,
                        if (ok) "Reference GPS '$scopeLabel' ke workers ke liye Firebase par push ho gaya!" else "Firebase sync error",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showLiveEngineRulesDialog() {
        val rules = OutOfBoxTruthEngine.getLiveRules(activity)
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }
        val etFinalMins = EditText(activity).apply {
            hint = "Final Commit Window (Mins before 12h end, default 40)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(rules.finalCommitRemainingMins.toString())
        }
        val etBreakMins = EditText(activity).apply {
            hint = "Food/Bath Break Allowance Mins (default 120)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(rules.protectedFoodBreakMins.toString())
        }
        val etBlackoutMins = EditText(activity).apply {
            hint = "Shift Handover Blackout Mins (default 42)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(rules.handoverBlackoutMins.toString())
        }
        val etMinSteps = EditText(activity).apply {
            hint = "Min Silicon Shift Steps for Double Duty PP (default 180)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(rules.minDoubleDutySteps.toString())
        }
        layout.addView(TextView(activity).apply { text = "Final Lock Minutes Remaining (Default 40m = 07:20):"; textSize = 11f })
        layout.addView(etFinalMins)
        layout.addView(TextView(activity).apply { text = "Protected Food/Bath Break Minutes (Default 120m):"; textSize = 11f })
        layout.addView(etBreakMins)
        layout.addView(TextView(activity).apply { text = "Handover Blackout Minutes After 8 PM (Default 42m):"; textSize = 11f })
        layout.addView(etBlackoutMins)
        layout.addView(TextView(activity).apply { text = "Min Silicon Shift Steps for Double Duty PP (Default 180):"; textSize = 11f })
        layout.addView(etMinSteps)

        AlertDialog.Builder(activity)
            .setTitle("⚡ Live Engine Rules (Zero-APK Hot Update)")
            .setMessage("Bina naya APK install kiye sabhi worker phones ke rules 5 second mein update karein:")
            .setView(layout)
            .setPositiveButton("Broadcast Live Rules") { _, _ ->
                val fMins = etFinalMins.text.toString().toIntOrNull() ?: 40
                val bMins = etBreakMins.text.toString().toIntOrNull() ?: 120
                val hMins = etBlackoutMins.text.toString().toIntOrNull() ?: 42
                val sSteps = etMinSteps.text.toString().toIntOrNull() ?: 180
                FirebaseSyncManager.get(activity).broadcastLiveEngineRules(fMins, bMins, hMins, sSteps) { ok ->
                    Toast.makeText(
                        activity,
                        if (ok) "Live Rules sabhi worker phones ke liye Firebase par push ho gaye!" else "Failed to push rules",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSendWorkerReminderDialog(w: FirebaseWorkerNode, issues: List<String>) {
        val fb = FirebaseSyncManager.get(activity)
        val hasValidPhone = AppHealthManager.isValidIndianMobile(w.phone)
        MasterSheetUi.showOptionsSheet(
            activity = activity,
            title = "Send Reminder · ${w.name}",
            subtitle = if (hasValidPhone) "Phone: ${w.phone} • Choose in-app push or WhatsApp" else "No phone saved — In-App Push works directly via device ID",
            options = listOf(
                MasterSheetUi.SheetOption(
                    "⬇️",
                    "App Update Reminder (In-App + Voice)",
                    "High-priority notification + Kore Hindi update guide (No phone needed)",
                    "#ECFDF5",
                    "#047857"
                ) {
                    fb.sendRemoteNudge(
                        w.deviceId,
                        "UPDATE",
                        "⬇️ Auto Hajri Update Zaroori Hai",
                        "Naya Auto Hajri update aa gaya hai. App kholkar 1 tap mein update kar lein."
                    ) { ok ->
                        Toast.makeText(activity, if (ok) "🔔 In-App Update Reminder bhej diya!" else "Firebase error", Toast.LENGTH_SHORT).show()
                    }
                },
                MasterSheetUi.SheetOption(
                    "🩺",
                    "Fix Permissions / Battery Reminder",
                    "Opens App Health Manager with 1-tap fix on worker's phone",
                    "#FFF1F2",
                    "#BE123C"
                ) {
                    fb.sendRemoteNudge(
                        w.deviceId,
                        "FIX_HEALTH",
                        "🩺 Auto Hajri Setting Fix Karein",
                        "Aapke phone mein setting issue hai (${issues.joinToString(", ").ifBlank { "Permissions/Battery" }}). App kholkar Fix par tap karein."
                    ) { ok ->
                        Toast.makeText(activity, if (ok) "🔔 In-App Health Reminder bhej diya!" else "Firebase error", Toast.LENGTH_SHORT).show()
                    }
                },
                MasterSheetUi.SheetOption(
                    "📱",
                    "Request Valid 10-Digit Mobile Number",
                    "Prompts worker to enter their real 10-digit Indian mobile number",
                    "#FEF3C7",
                    "#B45309"
                ) {
                    fb.sendRemoteNudge(
                        w.deviceId,
                        "FIX_PHONE",
                        "📱 Apna 10-Digit Mobile Number Daalein",
                        "Auto Hajri mein aapka mobile number galat ya missing hai. App kholkar sahi 10-digit number save karein."
                    ) { ok ->
                        Toast.makeText(activity, if (ok) "🔔 Mobile Number Reminder bhej diya!" else "Firebase error", Toast.LENGTH_SHORT).show()
                    }
                },
                MasterSheetUi.SheetOption(
                    "📲",
                    if (hasValidPhone) "Send Update Link on WhatsApp" else "Share Update Link to Factory Group",
                    if (hasValidPhone) "Opens WhatsApp directly for ${w.phone}" else "Pick your factory WhatsApp group or contact",
                    "#EEF2FF",
                    "#3730A3"
                ) {
                    val apkLink = "https://github.com/mythakraj-eng/Auto-Hajri-tracker/releases/download/latest-apk/AutoHajriPro_Worker.apk"
                    val issueNote = if (issues.isNotEmpty()) " (${issues.joinToString(", ")})" else ""
                    val msg = "Namaste ${w.name}, Auto Hajri Pro ka naya update aa gaya hai$issueNote. Is link par tap karke update kar lein: $apkLink"
                    val ten = AppHealthManager.extractTenDigitIndianMobile(w.phone)
                    val uri = if (ten != null) {
                        Uri.parse("https://wa.me/91$ten?text=${Uri.encode(msg)}")
                    } else {
                        Uri.parse("https://wa.me/?text=${Uri.encode(msg)}")
                    }
                    runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                }
            )
        )
    }

    private fun showEditWorkerDialog(w: FirebaseWorkerNode) {
        MasterSheetUi.showEditWorkerSheet(activity, w) { name, phone, company, role ->
            FirebaseSyncManager.get(activity).updateRemoteWorkerProfile(
                w.deviceId,
                name,
                phone,
                company,
                role
            ) {
                refreshFirebaseData(showToast = true)
            }
        }
    }

    private fun exportAllWorkersCsv(list: List<FirebaseWorkerNode>) {
        runCatching {
            val sb = StringBuilder()
            sb.append("Worker Name,Mobile Number,Company Name,Role,Phone Model,Today Status,Total Hajri Units (P),Double Duty (PP),Shift Changes,Absent Days\n")
            for (w in list) {
                sb.append("\"${w.name}\",\"${w.phone}\",\"${w.companyName}\",\"${w.role}\",\"${w.deviceModel}\",\"${w.todayBadge}\",${w.totalUnits},${w.doubleCount},${w.shiftChangeCount},${w.absentCount}\n")
            }
            val dir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: activity.filesDir
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "AutoHajri_Master_Report_${SimpleDateFormat("yyyy_MM_dd", Locale.US).format(Date())}.csv")
            file.writeText(sb.toString(), Charsets.UTF_8)

            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_SUBJECT, "Auto Hajri Master Report CSV")
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(Intent.createChooser(intent, "Export Excel CSV Report"))
        }.onFailure {
            Toast.makeText(activity, "CSV export error: ${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareSummaryReportViaWhatsApp(list: List<FirebaseWorkerNode>) {
        val activeComp = FirebaseSyncManager.get(activity).getActiveCompanyProfile()
        val sb = StringBuilder()
        sb.append("👑 *Master Auto Hajri — ${activeComp.companyName} Live Report*\n")
        sb.append("Date: ${SimpleDateFormat("dd MMM yyyy", Locale.US).format(Date())}\n")
        sb.append("Total Workers: ${list.size}\n\n")
        for ((i, w) in list.withIndex()) {
            sb.append("${i + 1}. *${w.name}* (${w.phone}) — ${w.companyName}\n")
            sb.append("   Today: [${w.todayBadge}] • Month: *${w.totalUnits} Hajri* (${w.doubleCount} PP, ${w.absentCount} A)\n")
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, sb.toString())
        }
        activity.startActivity(Intent.createChooser(intent, "Share Hajri Summary via"))
    }

    private fun shareWorkerApkLink() {
        val activeComp = FirebaseSyncManager.get(activity).getActiveCompanyProfile()
        val shareText = "🏭 *${activeComp.companyName}* — Auto Hajri Pro (100% Automatic GPS Attendance App) yahan se download aur install karein:\n" +
            InstallTelemetryManager.WORKER_APK_DIRECT_URL
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Auto Hajri Pro Worker APK")
            putExtra(Intent.EXTRA_TEXT, shareText)
        }
        activity.startActivity(Intent.createChooser(intent, "Share Worker APK Link via"))
    }

    private fun roundedRect(bgHex: String, radiusPx: Int, strokeHex: String? = null, strokePx: Int = 0): GradientDrawable {
        return GradientDrawable().apply {
            cornerRadius = radiusPx.toFloat()
            setColor(Color.parseColor(bgHex))
            if (strokeHex != null && strokePx > 0) {
                setStroke(strokePx, Color.parseColor(strokeHex))
            }
        }
    }

    private class DonutRingView(context: Context, private val pct: Int, private val colorHex: String) : View(context) {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 18f
            color = Color.parseColor("#E2E8F0")
        }
        private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 18f
            strokeCap = Paint.Cap.ROUND
            color = Color.parseColor(colorHex)
        }
        private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0F172A")
            textSize = 34f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        private val rect = RectF()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val pad = 16f
            rect.set(pad, pad, width - pad, height - pad)
            canvas.drawArc(rect, 0f, 360f, false, bgPaint)
            canvas.drawArc(rect, -90f, (pct.coerceIn(0, 100) * 360f) / 100f, false, fgPaint)
            canvas.drawText("$pct%", width / 2f, height / 2f + 12f, txtPaint)
        }
    }

    private class TrendChartView(context: Context) : View(context) {
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
            color = Color.parseColor("#10B981")
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#059669")
        }
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.parseColor("#E2E8F0")
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 20f || h <= 20f) return
            canvas.drawLine(16f, h * 0.2f, w - 16f, h * 0.2f, gridPaint)
            canvas.drawLine(16f, h * 0.5f, w - 16f, h * 0.5f, gridPaint)
            canvas.drawLine(16f, h * 0.8f, w - 16f, h * 0.8f, gridPaint)

            val pts = floatArrayOf(0.82f, 0.90f, 0.86f, 0.94f, 0.88f, 0.96f, 0.92f)
            val stepX = (w - 40f) / (pts.size - 1)
            var prevX = 20f
            var prevY = h - (pts[0] * (h - 30f))
            canvas.drawCircle(prevX, prevY, 7f, dotPaint)
            for (i in 1 until pts.size) {
                val cx = 20f + i * stepX
                val cy = h - (pts[i] * (h - 30f))
                canvas.drawLine(prevX, prevY, cx, cy, linePaint)
                canvas.drawCircle(cx, cy, 7f, dotPaint)
                prevX = cx
                prevY = cy
            }
        }
    }

    private class RadarZoneView(
        context: Context,
        private val projections: List<WorkerRadarProjection>,
        private val selectedId: String,
        private val topo: SpatialTopologySummary,
        private val blueprint: FactoryBlueprintSummary,
        private val centerLat: Double,
        private val centerLng: Double,
        private val onWorkerPinTapped: (FirebaseWorkerNode) -> Unit
    ) : View(context) {

        private data class PinHitTarget(
            val proj: WorkerRadarProjection,
            var drawX: Float,
            var drawY: Float,
            val trueX: Float,
            val trueY: Float,
            val radius: Float,
            val labelText: String,
            val labelWidth: Float,
            val minRingPx: Float,
            val maxRingPx: Float
        )

        private val pinTargets = mutableListOf<PinHitTarget>()

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#0B1120")
        }
        private val gridLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f
            color = Color.parseColor("#1E293B")
        }
        private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.8f
            color = Color.parseColor("#334155")
        }
        private val coreFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#2410B981")
        }
        private val coreStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.5f
            color = Color.parseColor("#10B981")
        }
        private val bufferStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.8f
            color = Color.parseColor("#818CF8")
            pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
        }
        private val outerRedBandStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.2f
            color = Color.parseColor("#66F43F5E")
            pathEffect = DashPathEffect(floatArrayOf(6f, 8f), 0f)
        }
        private val voxelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val driftLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.5f
            color = Color.parseColor("#FDE047")
            pathEffect = DashPathEffect(floatArrayOf(8f, 6f), 0f)
        }
        private val selectedRayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = Color.parseColor("#38BDF8")
            pathEffect = DashPathEffect(floatArrayOf(6f, 5f), 0f)
        }
        private val leaderLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.parseColor("#94A3B8")
            pathEffect = DashPathEffect(floatArrayOf(4f, 4f), 0f)
        }
        private val pinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val pinBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.2f
            color = Color.WHITE
        }
        private val selectedHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            color = Color.parseColor("#FDE047")
        }
        private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 18.5f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#DD0F172A")
        }
        private val labelBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
            color = Color.parseColor("#475569")
        }
        private val labelTxtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F8FAFC")
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        private val compassPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#94A3B8")
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        private val ringLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#6EE7B7")
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w / 2f
            val cy = h / 2f

            val rOuterLimit = minOf(w, h) * 0.44f
            val r150 = rOuterLimit * 0.50f
            val r260 = rOuterLimit * 0.74f
            val rOutsideMax = rOuterLimit * 0.94f

            canvas.drawRoundRect(RectF(0f, 0f, w, h), 28f, 28f, bgPaint)

            val step = 26f
            var gx = step
            while (gx < w) {
                canvas.drawLine(gx, 0f, gx, h, gridLinePaint)
                gx += step
            }
            var gy = step
            while (gy < h) {
                canvas.drawLine(0f, gy, w, gy, gridLinePaint)
                gy += step
            }

            canvas.drawLine(cx, 20f, cx, h - 20f, axisPaint)
            canvas.drawLine(20f, cy, w - 20f, cy, axisPaint)

            canvas.drawCircle(cx, cy, rOutsideMax, outerRedBandStroke)
            canvas.drawCircle(cx, cy, r260, bufferStroke)
            canvas.drawCircle(cx, cy, r150, coreFill)
            canvas.drawCircle(cx, cy, r150, coreStroke)

            ringLabelPaint.color = Color.parseColor("#6EE7B7")
            canvas.drawText("150m Factory Zone", cx, cy - r150 - 5f, ringLabelPaint)
            ringLabelPaint.color = Color.parseColor("#A5B4FC")
            canvas.drawText("260m Buffer", cx, cy - r260 - 5f, ringLabelPaint)
            ringLabelPaint.color = Color.parseColor("#FDA4AF")
            canvas.drawText("Outside (>260m)", cx, cy - rOutsideMax - 5f, ringLabelPaint)

            compassPaint.color = Color.parseColor("#FDE047")
            canvas.drawText("N ▲", cx, 18f, compassPaint)
            compassPaint.color = Color.parseColor("#94A3B8")
            canvas.drawText("S", cx, h - 6f, compassPaint)
            canvas.drawText("W", 16f, cy + 6f, compassPaint)
            canvas.drawText("E", w - 16f, cy + 6f, compassPaint)

            val scaleCorePxPerM = r150 / 150f

            for (v in topo.voxels.take(60)) {
                val vx = (cx + v.gridJ * 5f * scaleCorePxPerM).coerceIn(cx - r150, cx + r150)
                val vy = (cy - v.gridI * 5f * scaleCorePxPerM).coerceIn(cy - r150, cy + r150)
                voxelPaint.color = when (v.zoneType()) {
                    "CORE_WORK_FLOOR" -> Color.parseColor("#6610B981")
                    "COMPANY_ROOM" -> Color.parseColor("#AAFB923C")
                    "GATE_BUFFER" -> Color.parseColor("#556366F1")
                    else -> Color.parseColor("#22F43F5E")
                }
                canvas.drawRoundRect(RectF(vx - 5f, vy - 5f, vx + 5f, vy + 5f), 2.5f, 2.5f, voxelPaint)
            }

            // V11.1: Draw Crowdsourced / Self-Mapped Factory Building Polygon Outline
            val polyPts = blueprint.buildingPolygonOffsetsM
            if (polyPts.size >= 3) {
                for (i in polyPts.indices) {
                    val (e1, n1) = polyPts[i]
                    val (e2, n2) = polyPts[(i + 1) % polyPts.size]
                    val x1 = (cx + e1 * scaleCorePxPerM).coerceIn(cx - r150 * 0.92f, cx + r150 * 0.92f)
                    val y1 = (cy - n1 * scaleCorePxPerM).coerceIn(cy - r150 * 0.92f, cy + r150 * 0.92f)
                    val x2 = (cx + e2 * scaleCorePxPerM).coerceIn(cx - r150 * 0.92f, cx + r150 * 0.92f)
                    val y2 = (cy - n2 * scaleCorePxPerM).coerceIn(cy - r150 * 0.92f, cy + r150 * 0.92f)
                    canvas.drawLine(x1, y1, x2, y2, coreStroke)
                }
            }

            // V11.1: Draw Street Approach Vector -> Entry Gate Choke-Point Funnel -> Machine Floor Center
            val gLat = if (blueprint.gateLat > 1.0) blueprint.gateLat else topo.seedLat
            val gLng = if (blueprint.gateLng > 1.0) blueprint.gateLng else topo.seedLng
            if (gLat != 0.0 && gLng != 0.0) {
                val dNorthGate = ((gLat - centerLat) * 111_320.0).toFloat()
                val dEastGate = ((gLng - centerLng) * 111_320.0 * kotlin.math.cos(centerLat * Math.PI / 180.0)).toFloat()
                val gateX = (cx + dEastGate * scaleCorePxPerM).coerceIn(cx - r260 * 0.85f, cx + r260 * 0.85f)
                val gateY = (cy - dNorthGate * scaleCorePxPerM).coerceIn(cy - r260 * 0.85f, cy + r260 * 0.85f)
                val stRad = blueprint.streetBearingDeg * Math.PI / 180.0
                val streetX = (gateX + kotlin.math.sin(stRad).toFloat() * 38f).coerceIn(24f, w - 24f)
                val streetY = (gateY - kotlin.math.cos(stRad).toFloat() * 38f).coerceIn(24f, h - 24f)
                canvas.drawLine(streetX, streetY, gateX, gateY, driftLinePaint)
                canvas.drawLine(gateX, gateY, cx, cy, driftLinePaint)
                pinPaint.color = Color.parseColor("#F59E0B")
                canvas.drawCircle(gateX, gateY, 10f, pinPaint)
                canvas.drawText("Gate", gateX, gateY - 13f, labelTxtPaint)
            }

            pinPaint.color = Color.parseColor("#10B981")
            canvas.drawCircle(cx, cy, 8f, pinPaint)
            canvas.drawCircle(cx, cy, 8f, pinBorderPaint)

            pinTargets.clear()
            for (p in projections) {
                val wk = p.worker
                val dM = p.effectiveDistM

                val (targetRadiusPx, minBandPx, maxBandPx) = when {
                    dM <= 150f -> {
                        val frac = (dM / 150f).coerceIn(0f, 1f)
                        val rPx = r150 * (0.30f + 0.56f * frac)
                        Triple(rPx, 24f, (r150 - 14f).coerceAtLeast(28f))
                    }
                    dM <= 260f -> {
                        val frac = ((dM - 150f) / 110f).coerceIn(0f, 1f)
                        val bandMin = r150 + 16f
                        val bandMax = (r260 - 14f).coerceAtLeast(bandMin + 4f)
                        val rPx = bandMin + frac * (bandMax - bandMin)
                        Triple(rPx, bandMin, bandMax)
                    }
                    else -> {
                        val frac = ((dM - 260f) / 1200f).coerceIn(0f, 1f)
                        val bandMin = r260 + 20f
                        val bandMax = rOutsideMax.coerceAtLeast(bandMin + 6f)
                        val rPx = bandMin + frac * (bandMax - bandMin)
                        Triple(rPx, bandMin, bandMax)
                    }
                }

                val unitE = kotlin.math.sin(p.bearingRad).toFloat()
                val unitN = kotlin.math.cos(p.bearingRad).toFloat()
                val tx = cx + unitE * targetRadiusPx
                val ty = cy - unitN * targetRadiusPx
                val pinRad = if (wk.deviceId == selectedId) 22f else 18.5f

                val firstName = wk.name.trim().split("\\s+".toRegex()).firstOrNull()?.take(7) ?: "Worker"
                val distShort = when {
                    p.zoneCategory == "ROOM" -> "Room"
                    dM >= 1000f -> String.format(Locale.US, "%.1fkm", dM / 1000f)
                    else -> "${dM.toInt()}m"
                }
                val labelStr = "$firstName·$distShort"
                val lblW = labelTxtPaint.measureText(labelStr) + 14f

                pinTargets.add(
                    PinHitTarget(
                        proj = p,
                        drawX = tx,
                        drawY = ty,
                        trueX = tx,
                        trueY = ty,
                        radius = pinRad,
                        labelText = labelStr,
                        labelWidth = lblW,
                        minRingPx = minBandPx,
                        maxRingPx = maxBandPx
                    )
                )
            }

            for (pass in 0 until 10) {
                for (i in 0 until pinTargets.size) {
                    for (j in i + 1 until pinTargets.size) {
                        val a = pinTargets[i]
                        val b = pinTargets[j]
                        val minXSep = (a.labelWidth + b.labelWidth) * 0.52f + 8f
                        val minYSep = a.radius + b.radius + 26f
                        var dx = b.drawX - a.drawX
                        var dy = b.drawY - a.drawY

                        if (kotlin.math.abs(dx) < minXSep && kotlin.math.abs(dy) < minYSep) {
                            if (kotlin.math.abs(dx) < 1f && kotlin.math.abs(dy) < 1f) {
                                val ang = (i * 1.3 + j * 0.9)
                                dx = kotlin.math.cos(ang).toFloat() * 4f
                                dy = kotlin.math.sin(ang).toFloat() * 4f
                            }
                            val overlapX = minXSep - kotlin.math.abs(dx)
                            val overlapY = minYSep - kotlin.math.abs(dy)

                            if (overlapX < overlapY * 1.3f) {
                                val signX = if (dx >= 0f) 1f else -1f
                                val pushX = overlapX * 0.54f * signX
                                a.drawX -= pushX
                                b.drawX += pushX
                            } else {
                                val signY = if (dy >= 0f) 1f else -1f
                                val pushY = overlapY * 0.54f * signY
                                a.drawY -= pushY
                                b.drawY += pushY
                            }
                        }
                    }
                }

                for (t in pinTargets) {
                    val vx = t.drawX - cx
                    val vy = t.drawY - cy
                    val curR = kotlin.math.hypot(vx.toDouble(), vy.toDouble()).toFloat().coerceAtLeast(1f)
                    val clampedR = curR.coerceIn(t.minRingPx, t.maxRingPx)
                    t.drawX = (cx + (vx / curR) * clampedR).coerceIn(t.labelWidth / 2f + 8f, w - t.labelWidth / 2f - 8f)
                    t.drawY = (cy + (vy / curR) * clampedR).coerceIn(t.radius + 22f, h - t.radius - 30f)
                }
            }

            pinTargets.find { it.proj.worker.deviceId == selectedId }?.let { selPin ->
                canvas.drawLine(cx, cy, selPin.drawX, selPin.drawY, selectedRayPaint)
            }

            for (t in pinTargets) {
                if (kotlin.math.hypot((t.drawX - t.trueX).toDouble(), (t.drawY - t.trueY).toDouble()) > 7.0) {
                    canvas.drawLine(t.trueX, t.trueY, t.drawX, t.drawY, leaderLinePaint)
                    pinPaint.color = Color.parseColor(t.proj.zoneColorHex)
                    canvas.drawCircle(t.trueX, t.trueY, 3.5f, pinPaint)
                }
            }

            for (t in pinTargets) {
                val wk = t.proj.worker
                val isSel = wk.deviceId == selectedId

                pinPaint.color = Color.parseColor(t.proj.zoneColorHex)
                if (isSel) {
                    canvas.drawCircle(t.drawX, t.drawY, t.radius + 4.5f, selectedHaloPaint)
                }
                canvas.drawCircle(t.drawX, t.drawY, t.radius, pinPaint)
                canvas.drawCircle(t.drawX, t.drawY, t.radius, pinBorderPaint)

                val initials = wk.name.trim().split("\\s+".toRegex())
                    .mapNotNull { it.firstOrNull()?.uppercaseChar() }
                    .take(2).joinToString("")
                    .ifBlank { wk.name.take(2).uppercase() }
                canvas.drawText(initials, t.drawX, t.drawY + 6.5f, txtPaint)

                val tagTop = t.drawY + t.radius + 3f
                val tagRect = RectF(
                    t.drawX - t.labelWidth / 2f,
                    tagTop,
                    t.drawX + t.labelWidth / 2f,
                    tagTop + 20f
                )
                canvas.drawRoundRect(tagRect, 6f, 6f, labelBgPaint)
                canvas.drawRoundRect(tagRect, 6f, 6f, labelBorderPaint)
                canvas.drawText(t.labelText, t.drawX, tagTop + 15f, labelTxtPaint)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.action == MotionEvent.ACTION_DOWN) {
                val tx = event.x
                val ty = event.y
                val hit = pinTargets.minByOrNull {
                    kotlin.math.hypot((it.drawX - tx).toDouble(), (it.drawY - ty).toDouble())
                }
                if (hit != null && kotlin.math.hypot((hit.drawX - tx).toDouble(), (hit.drawY - ty).toDouble()) <= hit.radius + 28f) {
                    onWorkerPinTapped(hit.proj.worker)
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }

}
