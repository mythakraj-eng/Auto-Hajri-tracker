package com.autohajri.tracker

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.material.button.MaterialButton
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var store: AttendanceStore
    private var viewYear: Int = Calendar.getInstance().get(Calendar.YEAR)
    private var viewMonth: Int = Calendar.getInstance().get(Calendar.MONTH)
    private var selectedDateStr: String = ""
    private var afterPermissionAction: (() -> Unit)? = null

    private val foregroundPermsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val fineGranted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (fineGranted) {
            continuePermissionFlow()
        } else {
            afterPermissionAction = null
            Toast.makeText(this, "Precise GPS permission is required for automatic attendance", Toast.LENGTH_LONG).show()
            refreshAll()
        }
    }

    private val backgroundPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            val action = afterPermissionAction
            afterPermissionAction = null
            action?.invoke() ?: reRegisterGeofenceIfConfigured()
            requestBatteryOptimizationWhitelistIfNeeded()
            Toast.makeText(this, "24x7 Background Auto-Hajri Guard enabled", Toast.LENGTH_SHORT).show()
        } else {
            afterPermissionAction = null
            Toast.makeText(
                this,
                "For automatic attendance, allow location access all the time in App Settings.",
                Toast.LENGTH_LONG
            ).show()
        }
        refreshAll()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        store = AttendanceStore(this)

        var devTapCount = 0
        var lastDevTapMs = 0L
        findViewById<TextView>(R.id.tvAppTitle).setOnClickListener {
            val now = System.currentTimeMillis()
            if (now - lastDevTapMs > 2000L) devTapCount = 0
            lastDevTapMs = now
            devTapCount++
            if (devTapCount >= 5) {
                devTapCount = 0
                val devBox = findViewById<View>(R.id.devOptionsContainer)
                val show = devBox.visibility != View.VISIBLE
                val vis = if (show) View.VISIBLE else View.GONE
                devBox.visibility = vis
                findViewById<View>(R.id.llHeaderRadarStrip).visibility = vis
                findViewById<View>(R.id.tvGuardianHealth).visibility = vis
                Toast.makeText(
                    this,
                    if (show) "Developer Options Unlocked" else "Developer Options Hidden",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        selectedDateStr = store.todayStr()

        val firebaseSync = FirebaseSyncManager.get(this)
        if (firebaseSync.isConfigured()) {
            firebaseSync.startRealtimeListener()
            firebaseSync.syncAllLocalRecords()
            val profilePrefs = getSharedPreferences("auto_hajri_profile", MODE_PRIVATE)
            if (profilePrefs.getBoolean("profile_complete", false)) {
                firebaseSync.syncProfile(
                    profilePrefs.getString("display_name", "") ?: "",
                    profilePrefs.getString("phone_number", "") ?: ""
                )
            }
        }

        AutoAbsentWorker.schedule(this)
        GuardianWorker.schedule(this)
        ShiftBoundaryAlarmReceiver.scheduleNextBoundaryPulse(this)

        findViewById<MaterialButton>(R.id.btnSetCurrentGps).setOnClickListener {
            ensurePermissionsAndRun {
                captureAndSaveDutySpot()
            }
        }

        findViewById<MaterialButton>(R.id.btnBatteryShield).setOnClickListener {
            requestBatteryOptimizationWhitelistIfNeeded(forcePrompt = true)
        }

        findViewById<MaterialButton>(R.id.btnPrevMonth).setOnClickListener {
            viewMonth--
            if (viewMonth < 0) {
                viewMonth = 11
                viewYear--
            }
            renderCalendar()
        }

        findViewById<MaterialButton>(R.id.btnNextMonth).setOnClickListener {
            viewMonth++
            if (viewMonth > 11) {
                viewMonth = 0
                viewYear++
            }
            renderCalendar()
        }

        refreshAll()
        window.decorView.post { UserProfilePrompt.showIfNeeded(this) }
    }

    override fun onResume() {
        super.onResume()
        val firebaseSync = FirebaseSyncManager.get(this)
        if (firebaseSync.isConfigured()) {
            firebaseSync.syncAllLocalRecords()
            val profilePrefs = getSharedPreferences("auto_hajri_profile", MODE_PRIVATE)
            if (profilePrefs.getBoolean("profile_complete", false)) {
                firebaseSync.syncProfile(
                    profilePrefs.getString("display_name", "") ?: "",
                    profilePrefs.getString("phone_number", "") ?: ""
                )
            }
        }
        ShiftBoundaryAlarmReceiver.scheduleNextBoundaryPulse(this)
        if (GeofenceHelper.hasRequiredLocationPermissions(this)) {
            reRegisterGeofenceIfConfigured()
            probeLiveDistanceRadar()
        }
        refreshAll()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    @SuppressLint("BatteryLife")
    private fun requestBatteryOptimizationWhitelistIfNeeded(forcePrompt: Boolean = false) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (!GuardianEngine.isIgnoringBatteryOptimizations(this)) {
                try {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                } catch (_: Exception) {
                    if (forcePrompt) {
                        runCatching {
                            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                        }
                    }
                }
            } else if (forcePrompt) {
                Toast.makeText(this, "Battery Doze Shield is already active (Unrestricted)!", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun ensurePermissionsAndRun(onReady: () -> Unit) {
        afterPermissionAction = onReady
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            continuePermissionFlow()
        } else {
            foregroundPermsLauncher.launch(missing.toTypedArray())
        }
    }

    private fun continuePermissionFlow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val backgroundGranted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            if (!backgroundGranted) {
                backgroundPermLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                return
            }
        }
        val action = afterPermissionAction
        afterPermissionAction = null
        action?.invoke()
    }

    private fun reRegisterGeofenceIfConfigured() {
        val cfg = store.getConfig()
        if (cfg.isSet) {
            GeofenceHelper.registerDutyGeofence(
                this, cfg.lat, cfg.lng, cfg.radiusMeters, cfg.dwellMinutes
            ) {
                refreshAll()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun probeLiveDistanceRadar() {
        val cfg = store.getConfig()
        if (!cfg.isSet) return
        val hasFine = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFine) return

        val fused = LocationServices.getFusedLocationProviderClient(this)
        fused.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
            .addOnSuccessListener { loc ->
                if (loc != null) {
                    val wifiMatched = WifiAnchorHelper.isConnectedToAnchoredWifi(this)
                    val rawDist = store.calculateDistanceMeters(loc.latitude, loc.longitude, cfg.lat, cfg.lng)
                    val inside = ShiftPolicy.isInsideDutyZone(rawDist, loc.accuracy, cfg.radiusMeters, wifiMatched)
                    GuardianEngine.recordValidLocationEvidence(this, loc.time, inside)

                    val (marked, msg) = store.evaluateContinuousPresence(loc)
                    if (marked) {
                        NotificationHelper.show(this, "Auto Hajri Verified", msg)
                    } else if (inside) {
                        ActiveDwellVerificationWorker.scheduleAfterEnter(this, cfg.dwellMinutes)
                    }
                    refreshAll()
                }
            }
    }

    @SuppressLint("MissingPermission")
    private fun captureAndSaveDutySpot() {
        Toast.makeText(this, "Locking your Work Location + Indoor Wi-Fi Anchor…", Toast.LENGTH_SHORT).show()
        val fused = LocationServices.getFusedLocationProviderClient(this)
        fused.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
            .addOnSuccessListener { loc ->
                val elapsedAge = loc?.let {
                    if (it.elapsedRealtimeNanos > 0L) android.os.SystemClock.elapsedRealtime() - it.elapsedRealtimeNanos / 1_000_000L
                    else Long.MAX_VALUE
                }
                if (loc != null && loc.accuracy > 0f && loc.accuracy <= 85f &&
                    kotlin.math.abs(System.currentTimeMillis() - loc.time) <= 120_000L &&
                    elapsedAge != null && elapsedAge in 0L..120_000L) {
                    val cfg = store.getConfig()
                    GeofenceHelper.registerDutyGeofence(
                        this, loc.latitude, loc.longitude, cfg.radiusMeters, cfg.dwellMinutes,
                        persistNewWorkLocation = true
                    ) { registered ->
                        if (registered) {
                            store.saveLastRadarCheck(0f, true)
                            ActiveDwellVerificationWorker.scheduleAfterEnter(this, cfg.dwellMinutes)
                            requestBatteryOptimizationWhitelistIfNeeded()
                            refreshAll()
                            Toast.makeText(
                                this,
                                "Work location & Dual-Geofence locked! Zero-Fail Guardian V8 active.",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            Toast.makeText(
                                this,
                                "Could not activate the new location. Previous location is retained.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                } else {
                    Toast.makeText(this, "GPS signal not clear. Step near a window/gate and try again.", Toast.LENGTH_SHORT).show()
                }
            }
    }

    private fun refreshAll() {
        val cfg = store.getConfig()
        val hasPerms = GeofenceHelper.hasRequiredLocationPermissions(this)
        val guardianHealth = GuardianEngine.health(this)
        val (activeShift, dutyDate) = store.resolveShiftAndDutyDate()

        val btnBatteryShield = findViewById<MaterialButton>(R.id.btnBatteryShield)
        btnBatteryShield.visibility = if (guardianHealth.batteryUnrestricted) View.GONE else View.VISIBLE

        val healthText = when (guardianHealth.state) {
            "MONITORING_READY" -> "Guardian V8 · Dual-Fence + Doze Alarms Ready"
            "PERMISSION_REQUIRED" -> "Guardian V8 · Background location permission required"
            "LOCATION_DISABLED" -> "Guardian V8 · Phone location is disabled"
            "BATTERY_OPTIMIZED" -> "Guardian V8 · Tap 'Enable Doze Shield' below for 24x7 reliability"
            "GEOFENCE_NOT_CONFIRMED" -> "Guardian V8 · Geofence registration needs attention"
            "GUARDIAN_DELAYED" -> "Guardian V8 · Background work delayed by Android"
            "CLOCK_REVIEW_REQUIRED" -> "Guardian V8 · Device clock changed · attendance dates need review"
            else -> "Guardian V8 · Zero-Fail Multi-Signal Engine Active"
        }
        val guardianHealthView = findViewById<TextView>(R.id.tvGuardianHealth)
        val evidenceState = GuardianEngine.presenceState(this, dutyDate, activeShift).name.replace('_', ' ')
        guardianHealthView.text = "$healthText · Evidence: $evidenceState"
        guardianHealthView.setOnClickListener {
            if (guardianHealth.state == "CLOCK_REVIEW_REQUIRED") {
                AlertDialog.Builder(this)
                    .setTitle("Check device date and time")
                    .setMessage("The phone clock changed unexpectedly. Check that automatic date, time and time zone are correct. The affected dates will remain marked as incomplete even after you acknowledge this warning.")
                    .setNegativeButton("Not yet", null)
                    .setPositiveButton("I checked the clock") { _, _ ->
                        GuardianEngine.acknowledgeClockIntegrityReview(this)
                        refreshAll()
                    }
                    .show()
            } else if (guardianHealth.state == "BATTERY_OPTIMIZED") {
                requestBatteryOptimizationWhitelistIfNeeded(forcePrompt = true)
            }
        }

        val shiftText = if (activeShift == "DAY") {
            "Active Shift: Day (08:00 – 20:00) · Auto-Detect"
        } else {
            "Active Shift: Night (20:00 – 08:00) · Auto-Detect"
        }
        findViewById<TextView>(R.id.tvActiveShiftBanner).text = shiftText

        val tvGuardBadge = findViewById<TextView>(R.id.tvAutoGuardBadge)
        when {
            !cfg.isSet -> {
                tvGuardBadge.text = "○ SETUP GPS"
                tvGuardBadge.setBackgroundResource(R.drawable.bg_pill_amber)
                tvGuardBadge.setTextColor(Color.parseColor("#92400E"))
            }
            !hasPerms -> {
                tvGuardBadge.text = "● PERM NEEDED"
                tvGuardBadge.setBackgroundResource(R.drawable.bg_pill_rose)
                tvGuardBadge.setTextColor(Color.parseColor("#9F1239"))
            }
            !guardianHealth.batteryUnrestricted -> {
                tvGuardBadge.text = "● DOZE SHIELD"
                tvGuardBadge.setBackgroundResource(R.drawable.bg_pill_amber)
                tvGuardBadge.setTextColor(Color.parseColor("#92400E"))
            }
            else -> {
                tvGuardBadge.text = "● V8 GUARD"
                tvGuardBadge.setBackgroundResource(R.drawable.bg_pill_emerald)
                tvGuardBadge.setTextColor(Color.parseColor("#047857"))
            }
        }

        val (lastDist, insideZone, radarTime) = store.getLastRadarSummary()
        val tvRadarStrip = findViewById<TextView>(R.id.tvLiveRadarStrip)
        val tvZoneBadge = findViewById<TextView>(R.id.tvZoneDistanceBadge)
        if (cfg.isSet && lastDist >= 0f) {
            val distText = if (lastDist < 1000f) "${lastDist.toInt()}m eff. distance"
            else String.format(Locale.US, "%.1f km from Duty Center", lastDist / 1000f)
            val zoneState = if (insideZone) "INSIDE DUTY ZONE" else "OUTSIDE ZONE"
            tvRadarStrip.text = "$zoneState · $distText ($radarTime)"
            tvZoneBadge.text = if (insideZone) "IN ZONE (${lastDist.toInt()}m)" else "OUT (${lastDist.toInt()}m)"
            tvZoneBadge.setBackgroundResource(if (insideZone) R.drawable.bg_pill_emerald else R.drawable.bg_pill_slate)
            tvZoneBadge.setTextColor(Color.parseColor(if (insideZone) "#047857" else "#475569"))
        } else {
            tvRadarStrip.text = "Zero-Fail V8 Engine · Indoor GPS + Shift Boundary Alarms"
            tvZoneBadge.text = "V8 RADAR"
        }

        val displayDate = SimpleDateFormat("EEE, dd MMM yyyy", Locale.US).format(Date())
        findViewById<TextView>(R.id.tvTodayDate).text = "$displayDate  •  Duty Date: $dutyDate"

        val rec = store.getRecord(dutyDate)
        val tvStatus = findViewById<TextView>(R.id.tvTodayStatus)
        val tvDetail = findViewById<TextView>(R.id.tvTodayDetail)
        val tvBadge = findViewById<TextView>(R.id.tvTodayTagBadge)
        val tvDayShift = findViewById<TextView>(R.id.tvDayShiftStatus)
        val tvNightShift = findViewById<TextView>(R.id.tvNightShiftStatus)
        val boxDay = findViewById<LinearLayout>(R.id.boxDayShift)
        val boxNight = findViewById<LinearLayout>(R.id.boxNightShift)

        when (rec?.status) {
            "DOUBLE" -> {
                tvStatus.text = "Double Hajri Verified (2x)"
                tvStatus.setTextColor(Color.parseColor("#4F46E5"))
                tvDetail.text = "Day (08–20) + Night (20–08) continuous double duty auto-recorded!"
                tvBadge.text = "DOUBLE 2X"
                tvBadge.setBackgroundResource(R.drawable.bg_pill_indigo)
                tvBadge.setTextColor(Color.parseColor("#3730A3"))
            }
            "SHIFT_CHANGE" -> {
                tvStatus.text = "Shift Change Verified (⇄)"
                tvStatus.setTextColor(Color.parseColor("#D97706"))
                tvDetail.text = rec.note
                tvBadge.text = "SHIFT CHANGE"
                tvBadge.setBackgroundResource(R.drawable.bg_pill_amber)
                tvBadge.setTextColor(Color.parseColor("#92400E"))
            }
            "PRESENT" -> {
                tvStatus.text = "Hajri Verified (Present)"
                tvStatus.setTextColor(Color.parseColor("#059669"))
                tvDetail.text = rec.note
                tvBadge.text = "PRESENT ✓"
                tvBadge.setBackgroundResource(R.drawable.bg_pill_emerald)
                tvBadge.setTextColor(Color.parseColor("#047857"))
            }
            "ABSENT" -> {
                tvStatus.text = "Auto Absent Marked"
                tvStatus.setTextColor(Color.parseColor("#E11D48"))
                tvDetail.text = rec.note
                tvBadge.text = "ABSENT ✕"
                tvBadge.setBackgroundResource(R.drawable.bg_pill_rose)
                tvBadge.setTextColor(Color.parseColor("#9F1239"))
            }
            else -> {
                tvStatus.text = if (cfg.isSet) "Awaiting Duty Zone Dwell" else "Set Company GPS First"
                tvStatus.setTextColor(Color.parseColor("#0F172A"))
                tvDetail.text = "Company zone (${cfg.radiusMeters.toInt()}m + Indoor Buffer) mein ${cfg.dwellMinutes} min rukne par hajri apne aap lagegi. <35m short visit aur meal break duplicate blocked hain."
                tvBadge.text = if (activeShift == "DAY") "DAY WINDOW" else "NIGHT WINDOW"
                tvBadge.setBackgroundResource(R.drawable.bg_pill_slate)
                tvBadge.setTextColor(Color.parseColor("#475569"))
            }
        }

        if (rec?.dayMarked == true) {
            tvDayShift.text = "✓ In @ ${rec.dayTime}"
            tvDayShift.setTextColor(Color.parseColor("#047857"))
            boxDay.setBackgroundResource(R.drawable.bg_shift_panel_active)
        } else {
            tvDayShift.text = if (activeShift == "DAY") "Waiting Dwell..." else "Not Marked"
            tvDayShift.setTextColor(Color.parseColor("#64748B"))
            boxDay.setBackgroundResource(R.drawable.bg_shift_panel)
        }

        if (rec?.nightMarked == true) {
            tvNightShift.text = "✓ In @ ${rec.nightTime}"
            tvNightShift.setTextColor(Color.parseColor("#047857"))
            boxNight.setBackgroundResource(R.drawable.bg_shift_panel_active)
        } else {
            tvNightShift.text = if (activeShift == "NIGHT") "Waiting Dwell..." else "Not Marked"
            tvNightShift.setTextColor(Color.parseColor("#64748B"))
            boxNight.setBackgroundResource(R.drawable.bg_shift_panel)
        }

        val tvLoc = findViewById<TextView>(R.id.tvDutyLocation)
        tvLoc.text = if (cfg.isSet) {
            val wifiAnchored = if (WifiAnchorHelper.isConnectedToAnchoredWifi(this)) " · Wi-Fi Anchored" else ""
            String.format(
                Locale.US,
                "Work location locked · %.5f, %.5f · %dm Core / %dm Buffer%s",
                cfg.lat,
                cfg.lng,
                cfg.radiusMeters.toInt(),
                (cfg.radiusMeters * 1.85f).toInt(),
                wifiAnchored
            )
        } else {
            "Work location is not set. Tap Change Work Location while at work."
        }

        val dayNames = mapOf(
            Calendar.SUNDAY to "Sunday", Calendar.MONDAY to "Monday",
            Calendar.TUESDAY to "Tuesday", Calendar.WEDNESDAY to "Wednesday",
            Calendar.THURSDAY to "Thursday", Calendar.FRIDAY to "Friday",
            Calendar.SATURDAY to "Saturday"
        )
        findViewById<TextView>(R.id.tvRuleSummary).text =
            "Dwell: ${cfg.dwellMinutes}m + Active Timer · <35m Short-Visit Reversal: ON · Rollover Alarms: 08:02/20:02 · Off: ${dayNames[cfg.weekOffDay] ?: "Sunday"}"

        renderCalendar()
    }

    private fun renderCalendar() {
        val cfg = store.getConfig()
        val cal = Calendar.getInstance().apply {
            set(viewYear, viewMonth, 1)
        }
        val monthTitle = SimpleDateFormat("MMMM yyyy", Locale.US).format(cal.time)
        findViewById<TextView>(R.id.tvCalendarMonth).text = monthTitle

        val monthMap = store.getMonthRecords(viewYear, viewMonth)
        val totalUnits = monthMap.values.sumOf { it.hajriUnits() }
        val doubleDays = monthMap.values.count { it.status == "DOUBLE" }
        val shiftChangeDays = monthMap.values.count { it.status == "SHIFT_CHANGE" }
        val absentDays = monthMap.values.count { it.status == "ABSENT" }

        findViewById<TextView>(R.id.tvPresentCount).text = totalUnits.toString()
        findViewById<TextView>(R.id.tvDoubleCount).text = doubleDays.toString()
        findViewById<TextView>(R.id.tvShiftChangeCount).text = shiftChangeDays.toString()
        findViewById<TextView>(R.id.tvAbsentCount).text = absentDays.toString()

        val grid = findViewById<LinearLayout>(R.id.calendarGridContainer)
        grid.removeAllViews()

        val firstDayOfWeek = cal.get(Calendar.DAY_OF_WEEK) - 1
        val maxDays = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
        val todayStr = store.todayStr()

        var dayNum = 1
        val totalCells = firstDayOfWeek + maxDays
        val rows = (totalCells + 6) / 7

        for (r in 0 until rows) {
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(3), 0, dp(3)) }
            }

            for (c in 0 until 7) {
                val cellIndex = r * 7 + c
                val cellView = TextView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                        setMargins(dp(3), dp(2), dp(3), dp(2))
                    }
                    gravity = Gravity.CENTER
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                }

                if (cellIndex < firstDayOfWeek || dayNum > maxDays) {
                    cellView.text = ""
                    cellView.background = null
                } else {
                    val d = dayNum++
                    val dateStr = String.format(Locale.US, "%04d-%02d-%02d", viewYear, viewMonth + 1, d)
                    val rec = monthMap[dateStr]

                    val cellCal = Calendar.getInstance().apply {
                        set(viewYear, viewMonth, d)
                    }
                    val isWeekOff = cellCal.get(Calendar.DAY_OF_WEEK) == cfg.weekOffDay

                    val (bgColor, txtColor, mark) = when (rec?.status) {
                        "PRESENT" -> Triple("#DCFCE7", "#047857", "✓")
                        "DOUBLE" -> Triple("#E0E7FF", "#3730A3", "✓✓ 2x")
                        "SHIFT_CHANGE" -> Triple("#FEF3C7", "#92400E", "✓ ⇄")
                        "ABSENT" -> Triple("#FFE4E6", "#9F1239", "✕")
                        else -> if (isWeekOff) {
                            Triple("#F1F5F9", "#64748B", "WO")
                        } else {
                            Triple("#F8FAFC", "#475569", "·")
                        }
                    }

                    val drawable = GradientDrawable().apply {
                        cornerRadius = dp(12).toFloat()
                        setColor(Color.parseColor(bgColor))
                        if (dateStr == selectedDateStr) {
                            setStroke(dp(2), Color.parseColor("#0F172A"))
                        } else if (dateStr == todayStr) {
                            setStroke(dp(2), Color.parseColor("#4F46E5"))
                        }
                    }

                    cellView.background = drawable
                    cellView.setTextColor(Color.parseColor(txtColor))
                    cellView.text = "$d\n$mark"
                    cellView.setOnClickListener {
                        selectedDateStr = dateStr
                        renderCalendar()
                        updateSelectedDateLog(dateStr, rec, isWeekOff)
                    }
                }
                rowLayout.addView(cellView)
            }
            grid.addView(rowLayout)
        }

        val selParts = selectedDateStr.split("-")
        val selIsWeekOff = if (selParts.size == 3) {
            val sc = Calendar.getInstance().apply {
                set(selParts[0].toInt(), selParts[1].toInt() - 1, selParts[2].toInt())
            }
            sc.get(Calendar.DAY_OF_WEEK) == cfg.weekOffDay
        } else false
        updateSelectedDateLog(selectedDateStr, monthMap[selectedDateStr], selIsWeekOff)
    }

    private fun updateSelectedDateLog(dateStr: String, rec: HajriRecord?, isWeekOff: Boolean) {
        val tv = findViewById<TextView>(R.id.tvSelectedDateLog)
        if (rec == null) {
            val suffix = if (isWeekOff) "Weekly Off Day (No Auto-Absent)" else "Koi automatic shift entry record nahi hai."
            tv.text = "$dateStr  •  $suffix"
        } else {
            val dayPart = if (rec.dayMarked) "Day (08–20): ✓ ${rec.dayTime}" else "Day (08–20): —"
            val nightPart = if (rec.nightMarked) "Night (20–08): ✓ ${rec.nightTime}" else "Night (20–08): —"
            val units = "${rec.hajriUnits()} Hajri"
            tv.text = "$dateStr  •  ${rec.note} [$units]\n$dayPart   |   $nightPart"
        }
    }
}
