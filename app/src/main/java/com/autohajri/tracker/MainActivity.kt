package com.autohajri.tracker

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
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
    private var pendingGpsCapture: Boolean = false

    private val foregroundPermsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val fineGranted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true
        if (fineGranted) {
            requestBackgroundLocationIfNeeded()
            if (pendingGpsCapture) {
                pendingGpsCapture = false
                captureAndSaveDutySpot()
            } else {
                reRegisterGeofenceIfConfigured()
            }
        } else {
            Toast.makeText(this, "Auto-Hajri ke liye Precise GPS permission zaroori hai", Toast.LENGTH_SHORT).show()
            refreshAll()
        }
    }

    private val backgroundPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            reRegisterGeofenceIfConfigured()
            Toast.makeText(this, "24x7 Background Auto-Hajri Guard Active!", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(
                this,
                "Background Auto-Hajri ke liye Location Settings mein 'Allow all the time' chunein",
                Toast.LENGTH_LONG
            ).show()
        }
        refreshAll()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        store = AttendanceStore(this)
        selectedDateStr = store.todayStr()

        AutoAbsentWorker.schedule(this)
        AutoAbsentWorker.checkPastDaysAbsent(this)

        findViewById<MaterialButton>(R.id.btnSetCurrentGps).setOnClickListener {
            pendingGpsCapture = true
            ensurePermissionsAndRun {
                pendingGpsCapture = false
                captureAndSaveDutySpot()
            }
        }

        findViewById<MaterialButton>(R.id.btnManualLocation).setOnClickListener {
            showManualLocationDialog()
        }

        findViewById<MaterialButton>(R.id.btnProtectionSettings).setOnClickListener {
            showProtectionSettingsDialog()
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
    }

    override fun onResume() {
        super.onResume()
        probeLiveDistanceRadar()
        refreshAll()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun ensurePermissionsAndRun(onReady: () -> Unit) {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val allGranted = perms.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        if (allGranted) {
            requestBackgroundLocationIfNeeded()
            onReady()
        } else {
            foregroundPermsLauncher.launch(perms.toTypedArray())
        }
    }

    private fun requestBackgroundLocationIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                backgroundPermLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            }
        }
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
                    val dist = store.calculateDistanceMeters(
                        loc.latitude, loc.longitude, cfg.lat, cfg.lng
                    )
                    val (marked, msg) = store.evaluateContinuousPresence(dist)
                    if (marked) {
                        NotificationHelper.show(this, "Auto Hajri Verified", msg)
                    }
                    refreshAll()
                }
            }
    }

    @SuppressLint("MissingPermission")
    private fun captureAndSaveDutySpot() {
        Toast.makeText(this, "High-accuracy Duty GPS lock kar rahe hain...", Toast.LENGTH_SHORT).show()
        val fused = LocationServices.getFusedLocationProviderClient(this)
        fused.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
            .addOnSuccessListener { loc ->
                if (loc != null) {
                    val cfg = store.getConfig()
                    store.saveDutyLocation(loc.latitude, loc.longitude, cfg.radiusMeters)
                    store.saveLastRadarCheck(0f, true)
                    GeofenceHelper.registerDutyGeofence(
                        this, loc.latitude, loc.longitude, cfg.radiusMeters, cfg.dwellMinutes
                    ) {
                        refreshAll()
                    }
                    refreshAll()
                    Toast.makeText(
                        this,
                        "Duty Location Locked! ${cfg.dwellMinutes} min dwell guard active.",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(this, "GPS signal nahi mila, phone ka Location ON karein", Toast.LENGTH_SHORT).show()
                }
            }
    }

    private fun showManualLocationDialog() {
        val cfg = store.getConfig()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(14), dp(22), dp(8))
        }
        val etLat = EditText(this).apply {
            hint = "Company Latitude (e.g. 23.02250)"
            if (cfg.isSet) setText(cfg.lat.toString())
        }
        val etLng = EditText(this).apply {
            hint = "Company Longitude (e.g. 72.57140)"
            if (cfg.isSet) setText(cfg.lng.toString())
        }
        layout.addView(etLat)
        layout.addView(etLng)

        AlertDialog.Builder(this)
            .setTitle("Configure Duty Zone Coordinates")
            .setMessage("Google Maps se apni company/plant ke exact Lat & Lng daalein:")
            .setView(layout)
            .setPositiveButton("Lock Coordinates") { _, _ ->
                val lat = etLat.text.toString().trim().toDoubleOrNull()
                val lng = etLng.text.toString().trim().toDoubleOrNull()
                if (lat == null || lng == null || lat !in -90.0..90.0 || lng !in -180.0..180.0) {
                    Toast.makeText(this, "Valid Latitude (-90..90) aur Longitude (-180..180) daalein", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                store.saveDutyLocation(lat, lng, cfg.radiusMeters)
                ensurePermissionsAndRun {
                    GeofenceHelper.registerDutyGeofence(
                        this, lat, lng, cfg.radiusMeters, cfg.dwellMinutes
                    ) {
                        probeLiveDistanceRadar()
                        refreshAll()
                    }
                }
                refreshAll()
                Toast.makeText(this, "Company Duty Coordinates Locked!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showProtectionSettingsDialog() {
        val cfg = store.getConfig()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(14), dp(22), dp(8))
        }

        val tvDwell = TextView(this).apply {
            text = "Min Continuous Stay (Anti-False Hajri Filter):"
            setTypeface(null, Typeface.BOLD)
        }
        val dwellOptions = listOf(10, 15, 20, 30, 45)
        val spDwell = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                dwellOptions.map { "$it Minutes (Short visit ignored)" }
            )
            setSelection(dwellOptions.indexOf(cfg.dwellMinutes).coerceAtLeast(1))
        }

        val tvRad = TextView(this).apply {
            text = "Company Geofence Radius:"
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(12), 0, 0)
        }
        val radOptions = listOf(100f, 150f, 200f, 300f, 500f)
        val spRad = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                radOptions.map { "${it.toInt()} Meters" }
            )
            setSelection(radOptions.indexOf(cfg.radiusMeters).coerceAtLeast(1))
        }

        val tvOff = TextView(this).apply {
            text = "Weekly Off Day (No Auto-Absent):"
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(12), 0, 0)
        }
        val days = listOf("Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday")
        val dayConsts = listOf(
            Calendar.SUNDAY, Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY,
            Calendar.THURSDAY, Calendar.FRIDAY, Calendar.SATURDAY
        )
        val spOff = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, days)
            setSelection(dayConsts.indexOf(cfg.weekOffDay).coerceAtLeast(0))
        }

        layout.addView(tvDwell)
        layout.addView(spDwell)
        layout.addView(tvRad)
        layout.addView(spRad)
        layout.addView(tvOff)
        layout.addView(spOff)

        AlertDialog.Builder(this)
            .setTitle("Anti-False Hajri & Shift Protection")
            .setView(layout)
            .setPositiveButton("Save Rules") { _, _ ->
                val newDwell = dwellOptions[spDwell.selectedItemPosition]
                val newRad = radOptions[spRad.selectedItemPosition]
                val newOff = dayConsts[spOff.selectedItemPosition]
                store.saveProtectionRules(newRad, newDwell, newOff)
                if (cfg.isSet) {
                    GeofenceHelper.registerDutyGeofence(this, cfg.lat, cfg.lng, newRad, newDwell)
                }
                refreshAll()
                Toast.makeText(this, "Protection rules updated!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshAll() {
        val cfg = store.getConfig()
        val hasPerms = GeofenceHelper.hasRequiredLocationPermissions(this)
        val (activeShift, dutyDate) = store.resolveShiftAndDutyDate()

        val shiftText = if (activeShift == "DAY") {
            "Active Shift: Day (08:00 – 20:00) · Auto-Detect"
        } else {
            "Active Shift: Night (20:00 – 08:00) · Auto-Detect"
        }
        findViewById<TextView>(R.id.tvActiveShiftBanner).text = shiftText

        // Dynamic AUTO GUARD header badge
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
            else -> {
                tvGuardBadge.text = "● AUTO GUARD"
                tvGuardBadge.setBackgroundResource(R.drawable.bg_pill_emerald)
                tvGuardBadge.setTextColor(Color.parseColor("#047857"))
            }
        }

        // Live radar distance strip
        val (lastDist, insideZone, radarTime) = store.getLastRadarSummary()
        val tvRadarStrip = findViewById<TextView>(R.id.tvLiveRadarStrip)
        val tvZoneBadge = findViewById<TextView>(R.id.tvZoneDistanceBadge)
        if (cfg.isSet && lastDist >= 0f) {
            val distText = if (lastDist < 1000f) "${lastDist.toInt()}m from Duty Center"
            else String.format(Locale.US, "%.1f km from Duty Center", lastDist / 1000f)
            val zoneState = if (insideZone) "INSIDE DUTY ZONE" else "OUTSIDE ZONE"
            tvRadarStrip.text = "$zoneState · $distText ($radarTime)"
            tvZoneBadge.text = if (insideZone) "IN ZONE (${lastDist.toInt()}m)" else "OUT (${lastDist.toInt()}m)"
            tvZoneBadge.setBackgroundResource(if (insideZone) R.drawable.bg_pill_emerald else R.drawable.bg_pill_slate)
            tvZoneBadge.setTextColor(Color.parseColor(if (insideZone) "#047857" else "#475569"))
        } else {
            tvRadarStrip.text = "Zero-Touch Dwell Engine · 100% Automatic Mode"
            tvZoneBadge.text = "GPS RADAR"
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
                tvDetail.text = "Company zone (${cfg.radiusMeters.toInt()}m) mein ${cfg.dwellMinutes} min rukne par hajri apne aap lagegi. Short visit aur lunch break duplicate blocked hain."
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
            String.format(
                Locale.US,
                "Company GPS: %.5f, %.5f  (Zone: %dm)",
                cfg.lat,
                cfg.lng,
                cfg.radiusMeters.toInt()
            )
        } else {
            "Duty GPS Location abhi set nahi hai — neeche button dabayein"
        }

        val dayNames = mapOf(
            Calendar.SUNDAY to "Sunday", Calendar.MONDAY to "Monday",
            Calendar.TUESDAY to "Tuesday", Calendar.WEDNESDAY to "Wednesday",
            Calendar.THURSDAY to "Thursday", Calendar.FRIDAY to "Friday",
            Calendar.SATURDAY to "Saturday"
        )
        findViewById<TextView>(R.id.tvRuleSummary).text =
            "Anti-False Hajri Dwell: ${cfg.dwellMinutes} min · Break Deduplication: ON · Week-Off: ${dayNames[cfg.weekOffDay] ?: "Sunday"}"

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

        val firstDayOfWeek = cal.get(Calendar.DAY_OF_WEEK) - 1 // 0 = Sun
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
