package com.autohajri.tracker

import android.Manifest
import android.annotation.SuppressLint
import android.app.TimePickerDialog
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.material.button.MaterialButton
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var store: AttendanceStore

    private val foregroundPermsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val fineGranted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true
        if (fineGranted) {
            requestBackgroundLocationIfNeeded()
            captureAndSaveDutySpot()
        } else {
            Toast.makeText(this, "GPS permission zaroori hai", Toast.LENGTH_SHORT).show()
        }
    }

    private val backgroundPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(
                this,
                "Background Auto-Hajri ke liye 'Allow all the time' location chunein",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        store = AttendanceStore(this)
        AutoAbsentWorker.schedule(this)
        AutoAbsentWorker.checkAndMarkAbsent(this)

        findViewById<MaterialButton>(R.id.btnMarkPresent).setOnClickListener {
            store.markAttendance(store.todayStr(), "PRESENT", "Manual", overwrite = true)
            refreshUI()
        }

        findViewById<MaterialButton>(R.id.btnMarkAbsent).setOnClickListener {
            store.markAttendance(store.todayStr(), "ABSENT", "Manual", overwrite = true)
            refreshUI()
        }

        findViewById<MaterialButton>(R.id.btnSetDutySpot).setOnClickListener {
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
                captureAndSaveDutySpot()
            } else {
                foregroundPermsLauncher.launch(perms.toTypedArray())
            }
        }

        findViewById<MaterialButton>(R.id.btnChangeCutoff).setOnClickListener {
            val cfg = store.getConfig()
            TimePickerDialog(this, { _, hour, minute ->
                store.saveCutoff(hour, minute, cfg.weekOffDay)
                AutoAbsentWorker.checkAndMarkAbsent(this)
                refreshUI()
            }, cfg.cutoffHour, cfg.cutoffMinute, false).show()
        }

        refreshUI()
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

    @SuppressLint("MissingPermission")
    private fun captureAndSaveDutySpot() {
        Toast.makeText(this, "GPS location le rahe hain...", Toast.LENGTH_SHORT).show()
        val fused = LocationServices.getFusedLocationProviderClient(this)
        fused.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
            .addOnSuccessListener { loc ->
                if (loc != null) {
                    store.saveDutyLocation(loc.latitude, loc.longitude, 150f)
                    GeofenceHelper.registerDutyGeofence(this, loc.latitude, loc.longitude, 150f)
                    refreshUI()
                    Toast.makeText(this, "Duty spot save ho gaya! Auto-Hajri ON.", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "GPS signal nahi mila, Location ON karein", Toast.LENGTH_SHORT).show()
                }
            }
    }

    private fun refreshUI() {
        val today = store.todayStr()
        val displayDate = SimpleDateFormat("EEE, dd MMM yyyy", Locale.US).format(Date())
        findViewById<TextView>(R.id.tvTodayDate).text = displayDate

        val rec = store.getRecord(today)
        val tvStatus = findViewById<TextView>(R.id.tvTodayStatus)
        val tvDetail = findViewById<TextView>(R.id.tvTodayDetail)

        when (rec?.status) {
            "PRESENT" -> {
                tvStatus.text = "PRESENT"
                tvStatus.setTextColor(0xFF10B981.toInt())
                tvDetail.text = "Marked at ${rec.time} (${rec.mode})"
            }
            "ABSENT" -> {
                tvStatus.text = "ABSENT"
                tvStatus.setTextColor(0xFFE11D48.toInt())
                tvDetail.text = "Marked at ${rec.time} (${rec.mode})"
            }
            else -> {
                tvStatus.text = "Pending (Waiting for Duty)"
                tvStatus.setTextColor(0xFF0F172A.toInt())
                tvDetail.text = "Duty zone par pahunchte hi apne aap Present lagega."
            }
        }

        val cfg = store.getConfig()
        val tvLoc = findViewById<TextView>(R.id.tvDutyLocation)
        tvLoc.text = if (cfg.isSet) {
            "Saved: %.5f, %.5f (Radius: %dm)".format(cfg.lat, cfg.lng, cfg.radiusMeters.toInt())
        } else {
            "Duty location abhi set nahi hai"
        }

        val amPm = if (cfg.cutoffHour >= 12) "PM" else "AM"
        val h12 = if (cfg.cutoffHour % 12 == 0) 12 else cfg.cutoffHour % 12
        findViewById<TextView>(R.id.tvCutoffInfo).text =
            "Auto-Absent Cutoff: %d:%02d %s (Sun Off)".format(h12, cfg.cutoffMinute, amPm)

        val monthPrefix = today.substring(0, 7)
        val all = store.getAllRecords()
        val monthRecords = all.filter { it.date.startsWith(monthPrefix) }
        val pCount = monthRecords.count { it.status == "PRESENT" }
        val aCount = monthRecords.count { it.status == "ABSENT" }
        val total = pCount + aCount
        val pct = if (total > 0) (pCount * 100) / total else 0

        findViewById<TextView>(R.id.tvPresentCount).text = pCount.toString()
        findViewById<TextView>(R.id.tvAbsentCount).text = aCount.toString()
        findViewById<TextView>(R.id.tvPercent).text = "$pct%"

        val historyText = if (all.isEmpty()) {
            "Abhi koi record nahi hai."
        } else {
            all.take(15).joinToString("\n") { r ->
                "${r.date}  —  ${r.status} (${r.time}, ${r.mode})"
            }
        }
        findViewById<TextView>(R.id.tvHistoryList).text = historyText
    }
}
