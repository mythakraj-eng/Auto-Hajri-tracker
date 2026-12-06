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
import android.text.InputType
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
) {

    private var activeTab: String = "HOME"
    private var workerFilter: String = "ALL"
    private var isWorkerEditUnlocked: Boolean = false
    private var workersList: List<FirebaseWorkerNode> = emptyList()
    private var selectedWorker: FirebaseWorkerNode? = null
    private var installStats: MasterInstallStats = InstallTelemetryManager.getCachedStats(activity)

    private lateinit var rootLayout: LinearLayout
    private lateinit var viewportScroll: ScrollView
    private lateinit var viewportHost: LinearLayout
    private lateinit var bottomNavRow: LinearLayout

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

    fun buildRootView(): View {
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

        // 1. Load cached workers in 0ms
        val instantList = FirebaseSyncManager.get(activity).getCachedWorkersInstant()
        workersList = if (instantList.isNotEmpty()) instantList else listOf(buildSelfFallbackWorkerNode())
        selectedWorker = workersList.firstOrNull()

        // 2. Register Reactive Sync Listener so any edit updates all screens in 0ms
        FirebaseSyncManager.get(activity).registerUiSyncListener {
            syncInMemoryWorkersAndRender()
        }

        renderCurrentTab()
        refreshFirebaseData()
        return rootLayout
    }

    fun syncInMemoryWorkersAndRender() {
        val instant = FirebaseSyncManager.get(activity).getCachedWorkersInstant()
        if (instant.isNotEmpty()) {
            workersList = instant
            selectedWorker = if (selectedWorker == null) {
                workersList.firstOrNull()
            } else {
                workersList.find { it.deviceId == selectedWorker?.deviceId } ?: workersList.firstOrNull()
            }
        } else {
            workersList = listOf(buildSelfFallbackWorkerNode())
            selectedWorker = workersList.firstOrNull()
        }
        renderCurrentTab(preserveScroll = true)
    }

    fun refreshFirebaseData(showToast: Boolean = false) {
        installStats = InstallTelemetryManager.getCachedStats(activity)
        InstallTelemetryManager.fetchMasterInstallStats(activity) { freshStats ->
            installStats = freshStats
            renderCurrentTab()
        }
        FirebaseSyncManager.get(activity).fetchAllWorkersFromFirebase { list ->
            workersList = if (list.isNotEmpty()) list else listOf(buildSelfFallbackWorkerNode())
            if (selectedWorker == null) {
                selectedWorker = workersList.firstOrNull()
            } else {
                selectedWorker = workersList.find { it.deviceId == selectedWorker?.deviceId } ?: workersList.firstOrNull()
            }
            if (showToast) {
                Toast.makeText(
                    activity,
                    "Firebase Live Synced: ${workersList.size} Worker Phones",
                    Toast.LENGTH_SHORT
                ).show()
            }
            renderCurrentTab()
        }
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
            "SHIFT_CHANGE" -> "⇄"
            "ABSENT" -> "A"
            else -> "P"
        }
        return FirebaseWorkerNode(
            deviceId = prof.deviceId,
            name = prof.name.ifBlank { "Master Owner" },
            phone = prof.phone.ifBlank { "+91 —" },
            companyName = prof.companyName.ifBlank { "Auto Hajri Plant" },
            role = "Master Admin • Owner",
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
            aiMode = SpatialReinforcementEngine.getTopologySummary(activity, store).statusHeadline,
            rlDriftMeters = SpatialReinforcementEngine.getTopologySummary(activity, store).driftCorrectedMeters,
            rlConfidencePct = SpatialReinforcementEngine.getTopologySummary(activity, store).confidencePct,
            rlWorkVoxels = SpatialReinforcementEngine.getTopologySummary(activity, store).coreWorkVoxelCount,
            totalUnits = monthMap.values.sumOf { it.hajriUnits() },
            doubleCount = monthMap.values.count { it.status == "DOUBLE" },
            shiftChangeCount = monthMap.values.count { it.status == "SHIFT_CHANGE" },
            absentCount = monthMap.values.count { it.status == "ABSENT" },
            recordsMap = monthMap
        )
    }

    fun renderCurrentTab(preserveScroll: Boolean = true) {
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

    private fun buildHomeTab(host: LinearLayout) {
        val prof = FirebaseSyncManager.get(activity).getLocalProfile()
        val list = if (workersList.isNotEmpty()) workersList else listOf(buildSelfFallbackWorkerNode())
        val totalWorkers = maxOf(list.size, installStats.workerUniqueInstalls)
        val presentToday = list.count { it.todayStatus == "PRESENT" || it.todayStatus == "DOUBLE" || it.todayStatus == "SHIFT_CHANGE" || it.todayStatus == "WORKING" || it.todayStatus == "WORKING_DOUBLE" }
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
            text = "${prof.companyName.ifBlank { "Track • Manage • Grow" }} • V${BuildConfig.VERSION_NAME} Firebase"
            setTextColor(Color.parseColor("#C7D2FE"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
        })

        val btnCompactSwitch = TextView(activity).apply {
            text = "📅 Card View"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = roundedRect("#33FFFFFF", dp(12), "#55FFFFFF", dp(1))
            setOnClickListener { onSwitchToCalendarPopup() }
        }
        topBar.addView(titleCol)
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
            text = "✓ All Systems Active (Tap to Refresh)"
            setTextColor(Color.parseColor("#022C22"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTypeface(null, Typeface.BOLD)
        })
        bannerTextCol.addView(TextView(activity).apply {
            text = "GPS • 10-Sensor Habit AI • Firebase auto-hajri-default-rtdb Live"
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
            text = "Active Today: ${installStats.activeToday} Phones • GitHub DLs: ${installStats.githubTotalDownloads}"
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
            text = "Quick Actions"
            setTextColor(Color.parseColor("#334155"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(4), dp(14), 0, dp(8))
        })
        val qaRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val qas = listOf(
            Triple("👥", "Workers", "#ECFDF5") to { activeTab = "WORKERS"; renderCurrentTab() },
            Triple("📊", "Reports", "#E0F2FE") to { activeTab = "REPORTS"; renderCurrentTab() },
            Triple("📍", "Live Zone", "#FEF3C7") to { activeTab = "MAP"; renderCurrentTab() },
            Triple("📤", "Share APK", "#F3E8FF") to { shareWorkerApkLink() }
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

        for (w in list.take(6)) {
            feedCard.addView(buildWorkerRowView(w))
        }
        body.addView(feedCard)
        host.addView(body)
    }

    private fun buildWorkerRowView(w: FirebaseWorkerNode): View {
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
            background = roundedRect("#4F46E5", dp(20))
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                setMargins(0, 0, dp(10), 0)
            }
        }

        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val roomTag = if (w.isResident) " • 🏠 Room" else ""
        col.addView(TextView(activity).apply {
            text = "${w.name} (${w.deviceModel})$roomTag"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTypeface(null, Typeface.BOLD)
        })
        col.addView(TextView(activity).apply {
            text = "${w.companyName} • In: ${w.inTime} • Month: ${w.totalUnits}P (${w.doubleCount}PP)"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
        })

        val (bBg, bFg) = when (w.todayBadge) {
            "PP" -> "#EEF2FF" to "#3730A3"
            "P" -> "#ECFDF5" to "#047857"
            "⇄" -> "#FEF3C7" to "#92400E"
            "A" -> "#FFE4E6" to "#9F1239"
            else -> "#E0F2FE" to "#0369A1"
        }
        val badgeView = TextView(activity).apply {
            text = w.todayBadge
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
        val list = if (workersList.isNotEmpty()) workersList else listOf(buildSelfFallbackWorkerNode())
        host.addView(buildTopHeader("👥 Firebase Worker Directory (${list.size})", "Tap any worker to view profile, call, or inspect 3×11 calendar"))

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(18))
        }

        val filterScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
        }
        val filterRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val filters = listOf(
            "ALL" to "All (${list.size})",
            "PRESENT" to "Present",
            "DOUBLE" to "Double PP",
            "ROOM" to "🏠 Room Resident",
            "ABSENT" to "Absent"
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

        val filtered = list.filter { w ->
            when (workerFilter) {
                "PRESENT" -> w.todayStatus == "PRESENT" || w.todayStatus == "DOUBLE" || w.todayStatus == "SHIFT_CHANGE"
                "DOUBLE" -> w.todayStatus == "DOUBLE"
                "ROOM" -> w.isResident
                "ABSENT" -> w.todayStatus == "ABSENT"
                else -> true
            }
        }

        for (w in filtered) {
            body.addView(buildWorkerRowView(w))
        }
        host.addView(body)
    }

    private fun buildProfileTab(host: LinearLayout) {
        val w = selectedWorker ?: workersList.firstOrNull() ?: buildSelfFallbackWorkerNode()
        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            setBackgroundColor(Color.parseColor("#1E1B4B"))
        }
        topBar.addView(TextView(activity).apply {
            text = "← Workers"
            setTextColor(Color.parseColor("#C7D2FE"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                activeTab = "WORKERS"
                renderCurrentTab()
            }
        })
        topBar.addView(TextView(activity).apply {
            text = "Worker Profile"
            setTextColor(Color.WHITE)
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
                    if (isWorkerEditUnlocked) "🔓 Edit Mode UNLOCKED: Ab aap Calendar dates, GPS aur Worker Systems edit kar sakte hain"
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

        // Scroll-Safe Master Remote System Controls Bar (Protected by 🔒 / 🔓 Lock)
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

        val sysBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(8), 0, 0) }
        }

        fun requireUnlocked(action: () -> Unit) {
            if (!isWorkerEditUnlocked) {
                Toast.makeText(activity, "🔒 Scroll-Safe Lock ON hai! Edit karne ke liye upar '🔒 Locked (Tap to Edit)' dabayein.", Toast.LENGTH_SHORT).show()
            } else {
                action()
            }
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

        sysBtnRow.addView(btnRefGps)
        sysBtnRow.addView(btnAllSystems)
        sysBtnRow.addView(btnEditProf)
        sysCard.addView(sysBtnRow)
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

        val calCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedRect("#FFFFFF", dp(18), "#E2E8F0", dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(12), 0, 0) }
        }
        calCard.addView(TextView(activity).apply {
            text = "📅 Monthly 3×11 Hajri Calendar (${w.totalUnits}P • ${w.doubleCount}PP • ${w.shiftChangeCount}⇄ • ${w.absentCount}A)"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(8))
        })

        val nowCal = Calendar.getInstance()
        val year = nowCal.get(Calendar.YEAR)
        val month = nowCal.get(Calendar.MONTH)
        val maxDays = nowCal.getActualMaximum(Calendar.DAY_OF_MONTH)
        var dNum = 1
        for (r in 0 until 3) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                weightSum = 11f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(2), 0, dp(2)) }
            }
            for (c in 0 until 11) {
                val cell = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    minimumHeight = dp(36)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        setMargins(dp(1), dp(1), dp(1), dp(1))
                    }
                }
                if (dNum <= maxDays) {
                    val d = dNum++
                    val dStr = String.format(Locale.US, "%04d-%02d-%02d", year, month + 1, d)
                    val rec = w.recordsMap[dStr]
                    val (bg, fg, mk) = when (rec?.status) {
                        "PRESENT" -> Triple("#ECFDF5", "#047857", "P")
                        "DOUBLE" -> Triple("#EEF2FF", "#3730A3", "PP")
                        "WORKING" -> Triple("#E0F2FE", "#0369A1", "⏳")
                        "WORKING_DOUBLE" -> Triple("#FEF3C7", "#B45309", "P⏳")
                        "SHIFT_CHANGE" -> Triple("#FEF3C7", "#92400E", "⇄")
                        "ABSENT" -> Triple("#FFE4E6", "#9F1239", "A")
                        else -> Triple("#F8FAFC", "#64748B", "·")
                    }
                    cell.background = roundedRect(bg, dp(7))
                    cell.addView(TextView(activity).apply {
                        text = d.toString()
                        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9f)
                        setTextColor(Color.parseColor("#475569"))
                        gravity = Gravity.CENTER
                        includeFontPadding = false
                    })
                    cell.addView(TextView(activity).apply {
                        text = mk
                        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9.5f)
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor(fg))
                        gravity = Gravity.CENTER
                        includeFontPadding = false
                    })
                    cell.setOnClickListener {
                        if (!isWorkerEditUnlocked) {
                            Toast.makeText(
                                activity,
                                "🔒 Scroll-Safe Lock ON: Date $dStr ($mk) edit karne ke liye upar '🔒 Locked (Tap to Edit)' dabayein",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            showMasterOverrideDateDialog(w, dStr, rec)
                        }
                    }
                }
                row.addView(cell)
            }
            calCard.addView(row)
        }
        body.addView(calCard)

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
            val zoneVerdict = classifyWorkerZoneLabel(w)
            text = "• Live Status: $zoneVerdict\n• Silicon Shift Steps: ${w.shiftSteps} steps · Work Match: ${w.aiScore}%\n• Worker Live GPS: $coordsStr (${w.distanceMeters.toInt()}m from Floor Center)\n• Gate-to-Floor Auto-Shift: +${w.rlDriftMeters.toInt()}m (${w.rlConfidencePct}% Accuracy) · $refLabel\n• Today In: ${w.inTime} | Night: ${w.nightTime.ifBlank { "—" }}"
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setPadding(0, dp(4), 0, 0)
        })
        body.addView(aiCard)
        host.addView(body)
    }

    private fun buildReportsTab(host: LinearLayout) {
        val list = if (workersList.isNotEmpty()) workersList else listOf(buildSelfFallbackWorkerNode())
        host.addView(buildTopHeader("📊 Attendance Analytics & Reports", "30-Day Trend, Shift Breakdown & 1-Tap Excel/HTML/WhatsApp Export"))

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(18))
        }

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
            text = "Export All Workers Monthly Hajri Report"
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
        expRow.addView(btnCsv)
        expRow.addView(btnWaReport)
        expCard.addView(expRow)
        body.addView(expCard)
        host.addView(body)
    }

    private fun classifyWorkerZoneCategory(w: FirebaseWorkerNode): String {
        val isSleepingOrRoom = w.todayBadge == "🏠" ||
            (w.shiftSteps == 0 && w.aiMode.contains("ROOM/REST CLUSTER", ignoreCase = true)) ||
            (w.isResident && w.aiScore < 55 && w.shiftSteps < 60)
        val isOutside = !w.insideZone || w.distanceMeters > (w.dutyRadiusMeters.coerceAtLeast(150f) * 1.45f)
        return when {
            isOutside -> "OUTSIDE"
            isSleepingOrRoom -> "ROOM"
            w.todayStatus == "WORKING" || w.todayStatus == "WORKING_DOUBLE" -> "WORKING"
            else -> "FLOOR"
        }
    }

    private fun classifyWorkerZoneLabel(w: FirebaseWorkerNode): String {
        return when (classifyWorkerZoneCategory(w)) {
            "OUTSIDE" -> "🔴 Outside Factory (${formatDistanceReadable(w.distanceMeters)} away)"
            "ROOM" -> "🟠 In Company Room (${w.distanceMeters.toInt()}m · ${w.shiftSteps} Steps)"
            "WORKING" -> "⏳ Working Shift on Floor (${w.distanceMeters.toInt()}m from Center)"
            else -> "🟢 Active on Machine Floor (${w.distanceMeters.toInt()}m from Center)"
        }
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
        if (topo.convergedLat != 0.0 && topo.convergedLng != 0.0) {
            return topo.convergedLat to topo.convergedLng
        }
        val valid = list.filter { it.lastLat != 0.0 && it.lastLng != 0.0 }
        if (valid.isNotEmpty()) {
            val avgLat = valid.map { it.lastLat }.average()
            val avgLng = valid.map { it.lastLng }.average()
            return avgLat to avgLng
        }
        return 21.39701 to 72.93793
    }

    private fun compassDirectionBetween(centerLat: Double, centerLng: Double, targetLat: Double, targetLng: Double): String {
        if (targetLat == 0.0 || targetLng == 0.0) return "Center"
        val dN = (targetLat - centerLat) * 111_320.0
        val dE = (targetLng - centerLng) * 111_320.0 * kotlin.math.cos(centerLat * Math.PI / 180.0)
        if (kotlin.math.hypot(dN, dE) < 5.0) return "At Center"
        val deg = ((kotlin.math.atan2(dE, dN) * 180.0 / Math.PI) + 360.0) % 360.0
        val dirs = arrayOf("North", "North-East", "East", "South-East", "South", "South-West", "West", "North-West")
        val idx = (((deg + 22.5) % 360.0) / 45.0).toInt().coerceIn(0, 7)
        return dirs[idx]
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
        val list = if (workersList.isNotEmpty()) workersList else listOf(buildSelfFallbackWorkerNode())
        val sel = selectedWorker ?: list.first()
        val topo = SpatialReinforcementEngine.getTopologySummary(activity, store)
        val (centerLat, centerLng) = computeReferenceCenterLatLng(list, topo)

        host.addView(
            buildTopHeader(
                "📍 Live Factory Compass Radar & Zone Map",
                "True GPS Direction (N·E·S·W) • Tap Any Worker Pin on Radar or List Below"
            )
        )

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(18))
        }

        // 1. 4-Zone Human-Understandable Live Counter Strip
        val floorCount = list.count { classifyWorkerZoneCategory(it) == "FLOOR" }
        val workingCount = list.count { classifyWorkerZoneCategory(it) == "WORKING" }
        val roomCount = list.count { classifyWorkerZoneCategory(it) == "ROOM" }
        val outsideCount = list.count { classifyWorkerZoneCategory(it) == "OUTSIDE" }

        val zoneStrip = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(10)) }
        }
        val zoneSummaryItems = listOf(
            Triple("$floorCount", "🟢 Floor Verified", "#ECFDF5" to "#047857"),
            Triple("$workingCount", "⏳ Working Now", "#E0F2FE" to "#0369A1"),
            Triple("$roomCount", "🟠 In Room", "#FEF3C7" to "#B45309"),
            Triple("$outsideCount", "🔴 Outside", "#FFE4E6" to "#BE123C")
        )
        for ((cnt, lbl, colors) in zoneSummaryItems) {
            val (bg, fg) = colors
            val pill = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(8), dp(4), dp(8))
                background = roundedRect(bg, dp(12), fg, dp(1))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(2), 0, dp(2), 0)
                }
            }
            pill.addView(TextView(activity).apply {
                text = cnt
                setTextColor(Color.parseColor(fg))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
            })
            pill.addView(TextView(activity).apply {
                text = lbl
                setTextColor(Color.parseColor(fg))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9f)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
            })
            zoneStrip.addView(pill)
        }
        body.addView(zoneStrip)

        // 2. Interactive True-GPS Compass Radar with Anti-Overlap Pins & Tap-to-Select
        val radarView = RadarZoneView(
            context = activity,
            workers = list,
            selectedId = sel.deviceId,
            topo = topo,
            centerLat = centerLat,
            centerLng = centerLng,
            onWorkerPinTapped = { tappedWorker ->
                selectedWorker = tappedWorker
                renderCurrentTab(preserveScroll = true)
            }
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(300)
            )
        }
        body.addView(radarView)

        // Legend row right under Radar
        val legendRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(6), dp(6), dp(2))
        }
        legendRow.addView(TextView(activity).apply {
            text = "🎯 Green Center = Machine Floor   •   🟠 Orange Dot = Gate Lock   •   Tap any worker circle on radar"
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
        })
        body.addView(legendRow)

        // 3. Selected Worker Spotlight Card (Zero Repeated Text, Clear Metrics + 1-Tap Google Maps)
        val compassDir = compassDirectionBetween(centerLat, centerLng, sel.lastLat, sel.lastLng)
        val cleanZoneLabel = classifyWorkerZoneLabel(sel)
        val selCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = roundedRect("#FFFFFF", dp(18), "#4F46E5", dp(2))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(8), 0, 0) }
        }

        val selHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        selHeader.addView(TextView(activity).apply {
            text = "👤 ${sel.name}  [${sel.todayBadge}]"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        selHeader.addView(TextView(activity).apply {
            text = "${formatDistanceReadable(sel.distanceMeters)} ($compassDir)"
            setTextColor(Color.parseColor("#4F46E5"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTypeface(null, Typeface.BOLD)
        })
        selCard.addView(selHeader)

        selCard.addView(TextView(activity).apply {
            text = cleanZoneLabel
            setTextColor(Color.parseColor("#047857"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(4), 0, 0)
        })

        val gateShiftMeters = sel.rlDriftMeters.toInt()
        val gateShiftText = if (gateShiftMeters > 0) {
            "Gate Lock se +${gateShiftMeters}m andar Machine Floor par auto-corrected (${sel.rlConfidencePct}% Accuracy)"
        } else {
            "Direct Machine Floor GPS Locked (${sel.rlConfidencePct}% Accuracy)"
        }

        selCard.addView(TextView(activity).apply {
            text = "• 📞 ${sel.phone}  |  🕒 In: ${sel.inTime}${if (sel.nightTime.isNotBlank()) " · Night: ${sel.nightTime}" else ""}\n" +
                "• 👣 Physical Shift Steps: ${sel.shiftSteps} steps  |  🤖 Work Floor Sensor Match: ${sel.aiScore}%\n" +
                "• 🎯 AI Location Calibration: $gateShiftText"
            setTextColor(Color.parseColor("#334155"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setPadding(0, dp(6), 0, 0)
        })

        val selBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(10), 0, 0) }
        }
        val btnGoogleMaps = TextView(activity).apply {
            text = "🗺️ Open Worker on Google Maps"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = roundedRect("#059669", dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.2f).apply {
                setMargins(0, 0, dp(4), 0)
            }
            setOnClickListener {
                openCoordinateInGoogleMaps(sel.lastLat, sel.lastLng, "${sel.name} (${sel.todayBadge})")
            }
        }
        val btnOpenProfile = TextView(activity).apply {
            text = "👤 Profile & Edit"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = roundedRect("#4F46E5", dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f).apply {
                setMargins(dp(4), 0, 0, 0)
            }
            setOnClickListener {
                selectedWorker = sel
                isWorkerEditUnlocked = false
                activeTab = "PROFILE"
                renderCurrentTab(preserveScroll = false)
            }
        }
        selBtnRow.addView(btnGoogleMaps)
        selBtnRow.addView(btnOpenProfile)
        selCard.addView(selBtnRow)
        body.addView(selCard)

        // 4. All Workers Tappable Live Distance List (Tap any worker to focus on radar!)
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
            text = "👥 All Workers Live Radar Positions (Tap to Focus on Map)"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(6))
        })

        for (wk in list) {
            val isSel = wk.deviceId == sel.deviceId
            val wkDir = compassDirectionBetween(centerLat, centerLng, wk.lastLat, wk.lastLng)
            val wkZoneCat = classifyWorkerZoneCategory(wk)
            val (dotHex, zoneShort) = when (wkZoneCat) {
                "OUTSIDE" -> "#E11D48" to "Outside Gate"
                "ROOM" -> "#D97706" to "Company Room"
                "WORKING" -> "#0284C7" to "Working Floor"
                else -> "#059669" to "Machine Floor"
            }
            val itemRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = roundedRect(
                    if (isSel) "#EEF2FF" else "#F8FAFC",
                    dp(12),
                    if (isSel) "#4F46E5" else "#E2E8F0",
                    dp(if (isSel) 2 else 1)
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(4), 0, 0) }
                setOnClickListener {
                    selectedWorker = wk
                    renderCurrentTab(preserveScroll = true)
                }
            }
            itemRow.addView(TextView(activity).apply {
                text = wk.todayBadge
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                background = roundedRect(dotHex, dp(8))
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(26)).apply {
                    setMargins(0, 0, dp(10), 0)
                }
            })
            val infoCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            infoCol.addView(TextView(activity).apply {
                text = "${wk.name} • $zoneShort"
                setTextColor(Color.parseColor("#0F172A"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                setTypeface(null, Typeface.BOLD)
            })
            infoCol.addView(TextView(activity).apply {
                text = "Dist: ${formatDistanceReadable(wk.distanceMeters)} ($wkDir) • Steps: ${wk.shiftSteps} • AI: ${wk.aiScore}%"
                setTextColor(Color.parseColor("#64748B"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
            })
            itemRow.addView(infoCol)
            itemRow.addView(TextView(activity).apply {
                text = "🗺️"
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
                setPadding(dp(8), dp(4), dp(4), dp(4))
                setOnClickListener {
                    openCoordinateInGoogleMaps(wk.lastLat, wk.lastLng, wk.name)
                }
            })
            listCard.addView(itemRow)
        }
        body.addView(listCard)

        // 5. Clean, Understandable Factory AI Calibration Summary Card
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
            text = "🏭 Company Building & Gate Auto-Calibration Summary"
            setTextColor(Color.parseColor("#FDE047"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTypeface(null, Typeface.BOLD)
        })
        val floorSqMeters = maxOf(1, topo.coreWorkVoxelCount) * 25
        val gateSqMeters = topo.gateBufferVoxelCount * 25
        val roomSqMeters = topo.roomVoxelCount * 25
        rlCard.addView(TextView(activity).apply {
            text = String.format(
                Locale.US,
                "• AI Locked Machine Floor Center: %.5f, %.5f\n" +
                    "• Initial Gate Lock Reference: %.5f, %.5f (Auto-shifted +%.0fm inside shed)\n" +
                    "• Mapped Factory Areas: 🟢 Machine Floor (~%d sq.m) | 🟡 Gate Entry (~%d sq.m) | 🟠 Company Room (~%d sq.m)\n" +
                    "• Learned Building Shape: %.0fm Length × %.0fm Width (%d%% AI Map Confidence)",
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
        val prof = FirebaseSyncManager.get(activity).getLocalProfile()
        val cfg = store.getConfig()
        host.addView(buildTopHeader("⚙️ Master Settings & Management", "Company Profile, Geofence Rules, 10-Sensor Habit AI & Firebase Sync"))

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(18))
        }

        val items = listOf(
            Triple("👤", "My Master Profile & Company Name", "${prof.name} • ${prof.phone} • ${prof.companyName.ifBlank { "Set Company Name" }}") to {
                showSmartProfileOnboardingIfNeeded(activity, store, forceEdit = true) {
                    renderCurrentTab()
                }
            },
            Triple("📍", "Lock Current GPS as Company Duty Center", if (cfg.isSet) "Locked: ${String.format(Locale.US, "%.5f, %.5f", cfg.lat, cfg.lng)}" else "Tap to lock current GPS") to {
                onLockGps()
            },
            Triple("🌐", "Push Company Reference GPS to ALL Workers", "Remotely sets starting Reference Seed for all workers (+ AI Auto-Learn)") to {
                showFleetReferencePushDialog()
            },
            Triple("⚡", "Live Engine Rules (Zero-APK Instant Hot-Update)", "Change Last-40m Commit, Food Break & Step Thresholds remotely via Firebase") to {
                showLiveEngineRulesDialog()
            },
            Triple("🧭", "Enter Company Lat / Lng Manually", "Set exact Google Maps coordinates") to {
                onSetLatLng()
            },
            Triple("🛡️", "Geofence Radius, Dwell & Weekly Off Rules", "Radius: ${cfg.radiusMeters.toInt()}m • Dwell: ${cfg.dwellMinutes}m") to {
                onOpenGeofenceRules()
            },
            Triple("🏠", "Company Room Resident Shield & 10-Sensor Habit AI", CompanyRoomGuard.modeDisplayName(activity)) to {
                onOpenRoomGuard()
            },
            Triple("🔬", "Run Live 10-Sensor Personal Habit AI Diagnostic", "Inspect Fisher weights & Work vs Room Cluster score") to {
                onRunHabitAiDiag()
            },
            Triple("☁️", "Force Sync Firebase Realtime DB & Local Vault", "Project: auto-hajri-default-rtdb + Documents/AutoHajriVault") to {
                FirebaseSyncManager.get(activity).syncAllLocalRecords()
                PermanentHajriVault.backupAsync(activity)
                refreshFirebaseData(showToast = true)
            },
            Triple("📤", "Share Worker APK Link via WhatsApp", "Send AutoHajriPro_Worker.apk download link to workers") to {
                shareWorkerApkLink()
            },
            Triple("🔄", "Check for App Update (v${BuildConfig.VERSION_NAME})", "2020–2061 Permanent Signing Key • In-App 0%–100% OTA") to {
                onCheckOtaUpdate()
            },
            Triple("📅", "Switch to Compact 3-Row Pop-Up Calendar Card", "View your personal 3×11 floating attendance card") to {
                onSwitchToCalendarPopup()
            }
        )

        for ((meta, act) in items) {
            val (ic, title, sub) = meta
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = roundedRect("#FFFFFF", dp(16), "#E2E8F0", dp(1))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, 0, dp(8)) }
                setOnClickListener { act() }
            }
            val iconBox = TextView(activity).apply {
                text = ic
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
                background = roundedRect("#EEF2FF", dp(12))
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                    setMargins(0, 0, dp(12), 0)
                }
            }
            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(activity).apply {
                text = title
                setTextColor(Color.parseColor("#0F172A"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                setTypeface(null, Typeface.BOLD)
            })
            textCol.addView(TextView(activity).apply {
                text = sub
                setTextColor(Color.parseColor("#64748B"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            })
            row.addView(iconBox)
            row.addView(textCol)
            row.addView(TextView(activity).apply {
                text = "›"
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
                setTypeface(null, Typeface.BOLD)
            })
            body.addView(row)
        }
        host.addView(body)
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

    private fun showMasterOverrideDateDialog(w: FirebaseWorkerNode, dateStr: String, currentRec: HajriRecord?) {
        val curLabel = currentRec?.status ?: "EMPTY"
        val options = arrayOf(
            "✅ Set Single P — Day Shift (1 Hajri · Fix False PP)",
            "🌙 Set Single P — Night Shift (1 Hajri)",
            "⚡ Set Double PP — Day + Night (2 Hajri)",
            "⇄ Set Shift Change (1 Hajri)",
            "❌ Set Absent A (0 Hajri)",
            "🗑️ Clear / Delete Record for $dateStr"
        )
        val statusCodes = arrayOf("PRESENT_DAY", "PRESENT_NIGHT", "DOUBLE", "SHIFT_CHANGE", "ABSENT", "CLEAR")

        AlertDialog.Builder(activity)
            .setTitle("📅 Edit Hajri: ${w.name} ($dateStr · Now: $curLabel)")
            .setItems(options) { _, which ->
                val chosen = statusCodes[which]
                FirebaseSyncManager.get(activity).overrideRemoteWorkerDateRecord(
                    targetDeviceId = w.deviceId,
                    dateStr = dateStr,
                    newStatus = chosen,
                    existingInTime = currentRec?.dayTime?.ifBlank { w.inTime } ?: w.inTime
                ) { ok ->
                    Toast.makeText(
                        activity,
                        if (ok) "Updated $dateStr to $chosen for ${w.name} on Firebase!" else "Firebase sync error",
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshFirebaseData()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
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
        val hasWorkerLive = w.lastLat != 0.0 && w.lastLng != 0.0
        val workerLiveStr = if (hasWorkerLive) {
            String.format(Locale.US, "%.5f, %.5f", w.lastLat, w.lastLng)
        } else "Not reported yet"
        val masterCfgStr = if (cfg.isSet) {
            String.format(Locale.US, "%.5f, %.5f", cfg.lat, cfg.lng)
        } else "Not set on Master yet"

        val options = arrayOf(
            "📍 Use Worker's Current Live GPS ($workerLiveStr) as Reference",
            "👑 Push My Master Company GPS ($masterCfgStr) as Reference",
            "🧭 Enter Custom Google Maps Lat / Lng Reference"
        )

        AlertDialog.Builder(activity)
            .setTitle("📍 Set Reference GPS for ${w.name}")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        if (!hasWorkerLive) {
                            Toast.makeText(activity, "Worker live GPS abhi nahi aaya; Master GPS ya Custom Lat/Lng chunein", Toast.LENGTH_LONG).show()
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
                        if (!cfg.isSet) {
                            Toast.makeText(activity, "Pehle Master App mein Company GPS lock karein", Toast.LENGTH_LONG).show()
                        } else {
                            FirebaseSyncManager.get(activity).pushRemoteReferenceLocationForWorker(
                                w.deviceId, cfg.lat, cfg.lng, cfg.radiusMeters
                            ) { ok ->
                                Toast.makeText(
                                    activity,
                                    if (ok) "Master Reference GPS pushed to ${w.name}! AI Sensor Learning active." else "Firebase sync error",
                                    Toast.LENGTH_LONG
                                ).show()
                                refreshFirebaseData()
                            }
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
            hint = "Latitude (e.g. 21.17024)"
            setText(if (defaultLat != 0.0) defaultLat.toString() else "")
        }
        val etLng = EditText(activity).apply {
            hint = "Longitude (e.g. 72.83106)"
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
        val cfg = store.getConfig()
        if (!cfg.isSet) {
            Toast.makeText(activity, "Pehle Master App mein 'Lock Current GPS' ya 'Enter Lat/Lng' se Company GPS set karein", Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(activity)
            .setTitle("🌐 Push Reference GPS to ALL Workers")
            .setMessage(
                String.format(
                    Locale.US,
                    "Kya aap apni Company Reference Location (%.5f, %.5f · %dm) sabhi workers ke phone par bhejna chahte hain?\n\n• Workers ko koi setting nahi karni padegi.\n• AI + Sensors + Silicon Step-Hub is reference ke aas-paas exact machine floor khud map karenge.",
                    cfg.lat, cfg.lng, cfg.radiusMeters.toInt()
                )
            )
            .setPositiveButton("Push to All Workers") { _, _ ->
                FirebaseSyncManager.get(activity).broadcastFleetReferenceLocationToAllWorkers(
                    cfg.lat, cfg.lng, cfg.radiusMeters
                ) { ok ->
                    Toast.makeText(
                        activity,
                        if (ok) "Company Reference GPS sabhi workers ke liye Firebase par update ho gaya!" else "Firebase sync error",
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

    private fun showEditWorkerDialog(w: FirebaseWorkerNode) {
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }
        val etName = EditText(activity).apply {
            hint = "Worker Full Name"
            setText(w.name)
        }
        val etPhone = EditText(activity).apply {
            hint = "Mobile Number"
            inputType = InputType.TYPE_CLASS_PHONE
            setText(w.phone)
        }
        val etCompany = EditText(activity).apply {
            hint = "Company / Unit Name"
            setText(w.companyName)
        }
        val etRole = EditText(activity).apply {
            hint = "Role / Shift (e.g. Operator • Day Shift)"
            setText(w.role)
        }
        layout.addView(etName)
        layout.addView(etPhone)
        layout.addView(etCompany)
        layout.addView(etRole)

        AlertDialog.Builder(activity)
            .setTitle("✏️ Edit Worker Profile (Firebase Sync)")
            .setView(layout)
            .setPositiveButton("Save to Firebase") { _, _ ->
                FirebaseSyncManager.get(activity).updateRemoteWorkerProfile(
                    w.deviceId,
                    etName.text.toString(),
                    etPhone.text.toString(),
                    etCompany.text.toString(),
                    etRole.text.toString()
                ) {
                    refreshFirebaseData(showToast = true)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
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
        val sb = StringBuilder()
        sb.append("👑 *Master Auto Hajri — Live Fleet Report*\n")
        sb.append("Date: ${SimpleDateFormat("dd MMM yyyy", Locale.US).format(Date())}\n")
        sb.append("Total Workers: ${list.size}\n\n")
        for ((i, w) in list.withIndex()) {
            sb.append("${i + 1}. *${w.name}* (${w.phone})\n")
            sb.append("   Today: [${w.todayBadge}] • Month: *${w.totalUnits} Hajri* (${w.doubleCount} PP, ${w.absentCount} A)\n")
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, sb.toString())
        }
        activity.startActivity(Intent.createChooser(intent, "Share Hajri Summary via"))
    }

    private fun shareWorkerApkLink() {
        val shareText = "Auto Hajri Pro (100% Automatic GPS Attendance App) yahan se download aur install karein:\n" +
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
        private val workers: List<FirebaseWorkerNode>,
        private val selectedId: String,
        private val topo: SpatialTopologySummary,
        private val centerLat: Double,
        private val centerLng: Double,
        private val onWorkerPinTapped: (FirebaseWorkerNode) -> Unit
    ) : View(context) {

        private data class PinHitTarget(
            val worker: FirebaseWorkerNode,
            var drawX: Float,
            var drawY: Float,
            val trueX: Float,
            val trueY: Float,
            val radius: Float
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
        private val innerRingStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.parseColor("#4410B981")
            pathEffect = DashPathEffect(floatArrayOf(6f, 6f), 0f)
        }
        private val bufferStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.8f
            color = Color.parseColor("#818CF8")
            pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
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
        }
        private val pinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val pinBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.5f
            color = Color.WHITE
        }
        private val selectedHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            color = Color.parseColor("#FDE047")
        }
        private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#CC0F172A")
        }
        private val labelTxtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F8FAFC")
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        private val compassPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#94A3B8")
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        private val ringLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#6EE7B7")
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w / 2f
            val cy = h / 2f
            // rMax represents 260m buffer radius
            val rMax = minOf(w, h) * 0.42f
            val rCore = rMax * (150f / 260f) // 150m core boundary
            val rInner = rMax * (50f / 260f) // 50m inner machine floor ring
            val scalePxPerMeter = rMax / 260f

            canvas.drawRoundRect(RectF(0f, 0f, w, h), 28f, 28f, bgPaint)

            // Draw 5m x 5m background lattice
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

            // Draw Compass Crosshairs (North-South / East-West)
            canvas.drawLine(cx, 18f, cx, h - 18f, axisPaint)
            canvas.drawLine(18f, cy, w - 18f, cy, axisPaint)

            // Draw Distance Rings (260m Buffer, 150m Factory Zone, 50m Core)
            canvas.drawCircle(cx, cy, rMax, bufferStroke)
            canvas.drawCircle(cx, cy, rCore, coreFill)
            canvas.drawCircle(cx, cy, rCore, coreStroke)
            canvas.drawCircle(cx, cy, rInner, innerRingStroke)

            // Ring distance labels
            canvas.drawText("150m Factory Zone", cx, cy - rCore - 6f, ringLabelPaint)
            ringLabelPaint.color = Color.parseColor("#A5B4FC")
            canvas.drawText("260m Buffer", cx, cy - rMax - 6f, ringLabelPaint)
            ringLabelPaint.color = Color.parseColor("#6EE7B7")

            // Compass Labels (N, S, E, W)
            compassPaint.color = Color.parseColor("#FDE047")
            canvas.drawText("N ▲", cx, 22f, compassPaint)
            compassPaint.color = Color.parseColor("#94A3B8")
            canvas.drawText("S", cx, h - 8f, compassPaint)
            canvas.drawText("W", 18f, cy + 6f, compassPaint)
            canvas.drawText("E", w - 18f, cy + 6f, compassPaint)

            // Render learned 5m x 5m Q-Learning Voxels around center
            for (v in topo.voxels.take(80)) {
                val vx = (cx + v.gridJ * 5f * scalePxPerMeter).coerceIn(24f, w - 24f)
                val vy = (cy - v.gridI * 5f * scalePxPerMeter).coerceIn(24f, h - 24f)
                voxelPaint.color = when (v.zoneType()) {
                    "CORE_WORK_FLOOR" -> Color.parseColor("#7710B981")
                    "COMPANY_ROOM" -> Color.parseColor("#BBFB923C")
                    "GATE_BUFFER" -> Color.parseColor("#666366F1")
                    else -> Color.parseColor("#33F43F5E")
                }
                canvas.drawRoundRect(RectF(vx - 6f, vy - 6f, vx + 6f, vy + 6f), 3f, 3f, voxelPaint)
            }

            // Render True GPS Gate Seed Pin -> AI Floor Center Drift Arrow
            if (topo.seedLat != 0.0 && topo.seedLng != 0.0 && topo.driftCorrectedMeters >= 4f) {
                val dNorthGate = ((topo.seedLat - centerLat) * 111_320.0).toFloat()
                val dEastGate = ((topo.seedLng - centerLng) * 111_320.0 * kotlin.math.cos(centerLat * Math.PI / 180.0)).toFloat()
                val gateX = (cx + dEastGate * scalePxPerMeter).coerceIn(36f, w - 36f)
                val gateY = (cy - dNorthGate * scalePxPerMeter).coerceIn(36f, h - 36f)
                canvas.drawLine(gateX, gateY, cx, cy, driftLinePaint)
                pinPaint.color = Color.parseColor("#F59E0B")
                canvas.drawCircle(gateX, gateY, 11f, pinPaint)
                canvas.drawText("Gate", gateX, gateY - 14f, labelTxtPaint)
            }

            // Draw Factory Center Target Beacon
            pinPaint.color = Color.parseColor("#10B981")
            canvas.drawCircle(cx, cy, 10f, pinPaint)
            canvas.drawCircle(cx, cy, 10f, pinBorderPaint)

            // Compute TRUE GPS (North/East) Canvas Coordinates for Each Worker
            pinTargets.clear()
            for ((idx, wk) in workers.withIndex()) {
                val hasGps = wk.lastLat != 0.0 && wk.lastLng != 0.0
                val (rawDxMeters, rawDyNorthMeters) = if (hasGps) {
                    val dN = ((wk.lastLat - centerLat) * 111_320.0).toFloat()
                    val dE = ((wk.lastLng - centerLng) * 111_320.0 * kotlin.math.cos(centerLat * Math.PI / 180.0)).toFloat()
                    dE to dN
                } else {
                    val angle = idx * 1.25
                    val d = wk.distanceMeters.coerceIn(15f, 240f)
                    (kotlin.math.cos(angle) * d).toFloat() to (kotlin.math.sin(angle) * d).toFloat()
                }

                // Clamp distance to radar edge (255m visual max) while preserving exact compass bearing!
                val trueDistM = kotlin.math.hypot(rawDxMeters.toDouble(), rawDyNorthMeters.toDouble()).toFloat().coerceAtLeast(1f)
                val clampedDistM = trueDistM.coerceIn(14f, 252f)
                val unitE = rawDxMeters / trueDistM
                val unitN = rawDyNorthMeters / trueDistM

                val tx = (cx + unitE * clampedDistM * scalePxPerMeter).coerceIn(42f, w - 42f)
                val ty = (cy - unitN * clampedDistM * scalePxPerMeter).coerceIn(42f, h - 48f)
                val rad = if (wk.deviceId == selectedId) 24f else 20f

                pinTargets.add(
                    PinHitTarget(
                        worker = wk,
                        drawX = tx,
                        drawY = ty,
                        trueX = tx,
                        trueY = ty,
                        radius = rad
                    )
                )
            }

            // 6-Pass Anti-Collision Pin Separation so nearby workers NEVER overlap!
            val minSepPx = 54f
            for (pass in 0 until 6) {
                for (i in 0 until pinTargets.size) {
                    for (j in i + 1 until pinTargets.size) {
                        val a = pinTargets[i]
                        val b = pinTargets[j]
                        var dx = b.drawX - a.drawX
                        var dy = b.drawY - a.drawY
                        var dist = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
                        if (dist < minSepPx) {
                            if (dist < 1f) {
                                val ang = (i * 1.1 + j * 0.7)
                                dx = kotlin.math.cos(ang).toFloat()
                                dy = kotlin.math.sin(ang).toFloat()
                                dist = 1f
                            }
                            val push = (minSepPx - dist) * 0.52f
                            val ux = dx / dist
                            val uy = dy / dist
                            a.drawX = (a.drawX - ux * push).coerceIn(44f, w - 44f)
                            a.drawY = (a.drawY - uy * push).coerceIn(40f, h - 52f)
                            b.drawX = (b.drawX + ux * push).coerceIn(44f, w - 44f)
                            b.drawY = (b.drawY + uy * push).coerceIn(40f, h - 52f)
                        }
                    }
                }
            }

            // Draw Selected Worker Distance Ray from Center
            pinTargets.find { it.worker.deviceId == selectedId }?.let { selPin ->
                canvas.drawLine(cx, cy, selPin.drawX, selPin.drawY, selectedRayPaint)
            }

            // Draw Worker Pins & Name+Distance Labels
            for (t in pinTargets) {
                val wk = t.worker
                val isSel = wk.deviceId == selectedId

                // If pin was nudged away from true GPS spot to avoid overlap, draw a subtle leader line
                if (kotlin.math.hypot((t.drawX - t.trueX).toDouble(), (t.drawY - t.trueY).toDouble()) > 6.0) {
                    canvas.drawLine(t.trueX, t.trueY, t.drawX, t.drawY, leaderLinePaint)
                }

                val isRoomSleep = wk.todayBadge == "🏠" ||
                    (wk.shiftSteps == 0 && wk.aiMode.contains("ROOM/REST CLUSTER", ignoreCase = true))
                val isOutside = !wk.insideZone || wk.distanceMeters > (wk.dutyRadiusMeters.coerceAtLeast(150f) * 1.45f)

                pinPaint.color = when {
                    isOutside -> Color.parseColor("#E11D48")
                    isRoomSleep -> Color.parseColor("#D97706")
                    wk.todayBadge == "PP" -> Color.parseColor("#4F46E5")
                    wk.todayBadge == "⏳" || wk.todayBadge == "P⏳" -> Color.parseColor("#0284C7")
                    else -> Color.parseColor("#059669")
                }

                if (isSel) {
                    canvas.drawCircle(t.drawX, t.drawY, t.radius + 5f, selectedHaloPaint)
                }
                canvas.drawCircle(t.drawX, t.drawY, t.radius, pinPaint)
                canvas.drawCircle(t.drawX, t.drawY, t.radius, pinBorderPaint)

                val initials = wk.name.trim().split("\\s+".toRegex())
                    .mapNotNull { it.firstOrNull()?.uppercaseChar() }
                    .take(2).joinToString("")
                    .ifBlank { wk.name.take(2).uppercase() }
                canvas.drawText(initials, t.drawX, t.drawY + 7f, txtPaint)

                // Draw Compact First-Name + Meter Tag under each pin
                val firstName = wk.name.trim().split("\\s+".toRegex()).firstOrNull()?.take(7) ?: "Worker"
                val distShort = if (wk.distanceMeters >= 1000f) {
                    String.format(Locale.US, "%.1fkm", wk.distanceMeters / 1000f)
                } else {
                    "${wk.distanceMeters.toInt()}m"
                }
                val tagText = "$firstName·$distShort"
                val tagWidth = labelTxtPaint.measureText(tagText) + 14f
                val tagTop = t.drawY + t.radius + 3f
                val tagRect = RectF(t.drawX - tagWidth / 2f, tagTop, t.drawX + tagWidth / 2f, tagTop + 21f)
                canvas.drawRoundRect(tagRect, 6f, 6f, labelBgPaint)
                canvas.drawText(tagText, t.drawX, tagTop + 16f, labelTxtPaint)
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
                    onWorkerPinTapped(hit.worker)
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }

    companion object {
        fun showSmartProfileOnboardingIfNeeded(
            activity: AppCompatActivity,
            store: AttendanceStore,
            forceEdit: Boolean = false,
            onSaved: (() -> Unit)? = null
        ) {
            val fb = FirebaseSyncManager.get(activity)
            val current = fb.getLocalProfile()
            if (current.isRegistered && !forceEdit) return

            fb.autoFetchCompanyAndAreaName { autoCompany, masterLat, masterLng ->
                if (activity.isFinishing || activity.isDestroyed) return@autoFetchCompanyAndAreaName
                val refreshed = fb.getLocalProfile()
                if (refreshed.isRegistered && !forceEdit) return@autoFetchCompanyAndAreaName

                if (!store.getConfig().isSet && masterLat != null && masterLng != null) {
                    runCatching {
                        store.saveDutyLocation(masterLat, masterLng, 150f)
                    }
                }

                val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
                val layout = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(22), dp(14), dp(22), dp(8))
                }

                val etName = EditText(activity).apply {
                    hint = "Apna Naam (Full Name)"
                    setText(refreshed.name)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        setAutofillHints(View.AUTOFILL_HINT_NAME)
                        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
                    }
                }

                val etPhone = EditText(activity).apply {
                    hint = "Mobile Number (10-Digit)"
                    inputType = InputType.TYPE_CLASS_PHONE
                    setText(refreshed.phone)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        setAutofillHints(View.AUTOFILL_HINT_PHONE)
                        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
                    }
                }

                val etCompany = EditText(activity).apply {
                    hint = "Company / Factory Name"
                    setText(refreshed.companyName.ifBlank { autoCompany })
                }

                layout.addView(etName)
                layout.addView(etPhone)
                layout.addView(etCompany)

                AlertDialog.Builder(activity)
                    .setTitle(if (BuildConfig.IS_MASTER_APP) "👑 Master Profile & Company Setup" else "👷 Auto Hajri 1-Time Setup")
                    .setMessage("Naam, Mobile Number aur Company confirm karein (Firebase Backup ke liye):")
                    .setView(layout)
                    .setCancelable(forceEdit)
                    .setPositiveButton("Save & Activate") { _, _ ->
                        val name = etName.text.toString().trim().ifBlank { refreshed.name }
                        val phone = etPhone.text.toString().trim()
                        val comp = etCompany.text.toString().trim().ifBlank { autoCompany.ifBlank { "Auto Hajri Plant" } }
                        fb.saveLocalProfile(
                            name = name,
                            phone = phone,
                            companyName = comp,
                            role = if (BuildConfig.IS_MASTER_APP) "Master Admin • Owner" else "Worker • Auto Shift"
                        )
                        Toast.makeText(activity, "Profile & Firebase Cloud Backup Active!", Toast.LENGTH_SHORT).show()
                        onSaved?.invoke()
                    }
                    .apply {
                        if (forceEdit) setNegativeButton("Cancel", null)
                    }
                    .show()
            }
        }
    }
}
