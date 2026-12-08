package com.autohajri.tracker

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority

/**
 * V12.0 Unminimizable Gate Punch Activity (100% Play Protect Clean — Zero Overlay Permission):
 * Uses official Android lock-screen wake + FullScreenIntent + Back-button lock.
 * - Shows [ 🟢 TAP IN — START DUTY ] when approaching company at shift start.
 * - Shows [ ✅ TAP OUT — LOCK HAJRI (P) ] at shift end (last 40 minutes).
 * - Enforces all 4 Anti-Lie Systems live in foreground (100% immune to Oppo/Vivo background killers).
 */
class GatePunchActivity : AppCompatActivity(), SensorEventListener {

    companion object {
        const val EXTRA_MODE = "extra_punch_mode"
        const val EXTRA_SHIFT = "extra_punch_shift"
        const val EXTRA_DUTY_DATE = "extra_punch_duty_date"
    }

    private lateinit var store: AttendanceStore
    private lateinit var fusedClient: FusedLocationProviderClient
    private var sensorManager: SensorManager? = null

    private var punchMode: String = GatePunchTrigger.MODE_IN
    private var activeShift: String = "DAY"
    private var dutyDate: String = ""

    private var latestLocation: Location? = null
    private var latestDistanceMeters: Float = Float.MAX_VALUE
    private var latestAccuracyMeters: Float = 999f
    private var latestIsMock: Boolean = false
    private var isNearRoomPin: Boolean = false

    private var popupWalkSteps: Int = 0
    private var latestBootSteps: Int = 0
    private var punchCompleted: Boolean = false

    private lateinit var tvTitle: TextView
    private lateinit var tvSubtitle: TextView
    private lateinit var tvGpsPill: TextView
    private lateinit var tvAntiLie1: TextView
    private lateinit var tvAntiLie2: TextView
    private lateinit var tvAntiLie3: TextView
    private lateinit var tvAntiLie4: TextView
    private lateinit var btnPrimaryPunch: Button
    private lateinit var btnDismissOutside: Button

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return
            handleLiveLocation(loc)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Official Android lock-screen wake flags (no SYSTEM_ALERT_WINDOW needed)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setFinishOnTouchOutside(false)

        store = AttendanceStore(this)
        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager

        val (defaultShift, defaultDate) = FullShiftLedgerEngine.resolveShiftWithFinalWindowPriority(this, store)
        punchMode = intent.getStringExtra(EXTRA_MODE) ?: GatePunchTrigger.MODE_IN
        activeShift = intent.getStringExtra(EXTRA_SHIFT) ?: defaultShift
        dutyDate = intent.getStringExtra(EXTRA_DUTY_DATE) ?: defaultDate

        // Block Back button while worker is inside factory and hasn't punched yet
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (punchCompleted || latestDistanceMeters > 300f) {
                    finish()
                } else {
                    val label = if (punchMode == GatePunchTrigger.MODE_IN) "TAP IN" else "TAP OUT"
                    Toast.makeText(
                        this@GatePunchActivity,
                        "Please complete $label to lock your Hajri!",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        })

        buildUi()
        triggerWakeVibration()
        HindiVoiceAnnouncer.startLoudRepeatingLoop(
            this,
            if (punchMode == GatePunchTrigger.MODE_IN) R.raw.v12_tap_in else R.raw.v12_tap_out
        )
        startForegroundSensors()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#E6090D16"))
            setPadding(dp(18), dp(24), dp(18), dp(24))
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadius = dp(24).toFloat()
                setStroke(
                    dp(2),
                    if (punchMode == GatePunchTrigger.MODE_IN) Color.parseColor("#10B981") else Color.parseColor("#38BDF8")
                )
            }
            setPadding(dp(20), dp(22), dp(20), dp(22))
        }

        val badgeText = if (punchMode == GatePunchTrigger.MODE_IN) {
            "🟢 SHIFT START · TAP IN"
        } else {
            "✅ SHIFT END · TAP OUT (LOCK P)"
        }
        val tvBadge = TextView(this).apply {
            text = badgeText
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(if (punchMode == GatePunchTrigger.MODE_IN) Color.parseColor("#34D399") else Color.parseColor("#38BDF8"))
            gravity = Gravity.CENTER
        }
        card.addView(tvBadge)

        val profile = FirebaseSyncManager.get(this).getLocalProfile()
        val companyTitle = profile.companyName.ifBlank { "Company Factory" }
        tvTitle = TextView(this).apply {
            text = if (punchMode == GatePunchTrigger.MODE_IN) "Start $activeShift Shift" else "Complete $activeShift Shift"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(2))
        }
        card.addView(tvTitle)

        tvSubtitle = TextView(this).apply {
            text = "$companyTitle · $dutyDate"
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(14))
        }
        card.addView(tvSubtitle)

        tvGpsPill = TextView(this).apply {
            text = "📡 Acquiring live foreground GPS…"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FDE68A"))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        card.addView(tvGpsPill)

        val checksBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#162033"))
                cornerRadius = dp(14).toFloat()
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(12)
                bottomMargin = dp(16)
            }
        }

        fun makeCheckRow(initial: String): TextView = TextView(this).apply {
            text = initial
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, dp(3), 0, dp(3))
        }

        tvAntiLie1 = makeCheckRow("🛡️ Mock GPS Guard: Checking…")
        tvAntiLie2 = makeCheckRow("🛰️ Open-Sky Escape Guard: Clean (0m outside)")
        tvAntiLie3 = makeCheckRow("🚶 Room-Sleep Guard: Checking…")
        tvAntiLie4 = makeCheckRow("🕒 Silicon Shift Clock: Verified")
        checksBox.addView(tvAntiLie1)
        checksBox.addView(tvAntiLie2)
        checksBox.addView(tvAntiLie3)
        checksBox.addView(tvAntiLie4)
        card.addView(checksBox)

        btnPrimaryPunch = Button(this).apply {
            text = if (punchMode == GatePunchTrigger.MODE_IN) {
                "🟢  TAP IN — START DUTY"
            } else {
                "✅  TAP OUT — LOCK HAJRI (P)"
            }
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(if (punchMode == GatePunchTrigger.MODE_IN) Color.parseColor("#059669") else Color.parseColor("#0284C7"))
                cornerRadius = dp(16).toFloat()
            }
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setOnClickListener { attemptPunchAction() }
        }
        card.addView(btnPrimaryPunch)

        btnDismissOutside = Button(this).apply {
            text = "🏖️ Not at Factory / Dismiss"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
            }
            setOnClickListener {
                if (latestDistanceMeters > 300f || !store.getConfig().isSet) {
                    HindiVoiceAnnouncer.stopAll(this@GatePunchActivity)
                    NotificationHelper.clearGatePunchPrompt(this@GatePunchActivity)
                    finish()
                } else {
                    Toast.makeText(
                        this@GatePunchActivity,
                        "You are inside the factory (${latestDistanceMeters.toInt()}m) — tap ${if (punchMode == GatePunchTrigger.MODE_IN) "IN" else "OUT"} to record Hajri.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        card.addView(btnDismissOutside)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }
        root.addView(
            card,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        setContentView(scroll)
    }

    private fun triggerWakeVibration() {
        runCatching {
            val pattern = longArrayOf(0, 220, 140, 220)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(VibrationEffect.createWaveform(pattern, -1))
            } else {
                @Suppress("DEPRECATION")
                val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vib?.vibrate(VibrationEffect.createWaveform(pattern, -1))
                } else {
                    @Suppress("DEPRECATION")
                    vib?.vibrate(pattern, -1)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startForegroundSensors() {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (fine) {
            val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 3000L)
                .setMinUpdateIntervalMillis(1500L)
                .build()
            runCatching {
                fusedClient.requestLocationUpdates(req, locationCallback, Looper.getMainLooper())
                fusedClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
                    .addOnSuccessListener { loc -> if (loc != null) handleLiveLocation(loc) }
            }
        } else {
            tvGpsPill.text = "⚠️ Location permission missing — open app to grant"
        }

        sensorManager?.let { sm ->
            sm.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)?.let {
                sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
            }
            sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)?.let {
                sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
            }
        }
        refreshChecklistUi()
    }

    private fun handleLiveLocation(loc: Location) {
        latestLocation = loc
        latestIsMock = AntiLieGuard.isMockLocationProvider(loc)
        latestAccuracyMeters = loc.accuracy
        val cfg = store.getConfig()
        latestDistanceMeters = if (cfg.isSet) {
            store.calculateDistanceMeters(loc.latitude, loc.longitude, cfg.lat, cfg.lng)
        } else {
            0f
        }
        isNearRoomPin = CompanyRoomGuard.isResidentWorker(this) ||
            CompanyRoomGuard.isWithinRoomPin(this, loc.latitude, loc.longitude)
        refreshChecklistUi()
    }

    private fun refreshChecklistUi() {
        val cfg = store.getConfig()
        val shiftKey = "${dutyDate}_$activeShift"
        val locVerdict = if (latestLocation != null) {
            AntiLieGuard.verifyLocationForPunch(
                distanceMeters = latestDistanceMeters,
                accuracyMeters = latestAccuracyMeters,
                isMock = latestIsMock,
                configuredRadiusMeters = cfg.radiusMeters
            )
        } else null

        tvGpsPill.text = when {
            locVerdict == null -> "📡 Acquiring live foreground GPS…"
            locVerdict.allowed -> "📍 ${locVerdict.reason}"
            else -> "🚫 ${locVerdict.reason}"
        }
        tvGpsPill.setTextColor(
            when {
                locVerdict == null -> Color.parseColor("#FDE68A")
                locVerdict.allowed -> Color.parseColor("#34D399")
                else -> Color.parseColor("#FB7185")
            }
        )

        tvAntiLie1.text = if (latestIsMock) {
            "🚫 Mock GPS Guard: FAKE GPS BLOCKED"
        } else if (locVerdict?.allowed == true) {
            "✅ Mock GPS & Zone Guard: Verified"
        } else {
            "⏳ Mock GPS & Zone Guard: Waiting inside 200m"
        }

        val escapeMins = AntiLieGuard.getEscapeMinutes(this, shiftKey)
        tvAntiLie2.text = if (escapeMins > AntiLieGuard.MAX_ALLOWED_BREAK_MINUTES) {
            "🚫 Open-Sky Escape Guard: Outside ${escapeMins}m (limit 120m)"
        } else {
            "✅ Open-Sky Escape Guard: Clean (${escapeMins}m / 120m)"
        }

        val inSteps = AntiLieGuard.getPunchInBootSteps(this, shiftKey)
        val cumulativeSteps = if (latestBootSteps > 0 && inSteps > 0 && latestBootSteps >= inSteps) {
            latestBootSteps - inSteps
        } else popupWalkSteps
        val roomVerdict = AntiLieGuard.verifyRoomSleepGuard(
            isRoomResidentOrNearRoomPin = isNearRoomPin,
            isPunchOut = punchMode == GatePunchTrigger.MODE_OUT,
            livePopupSteps = popupWalkSteps,
            cumulativeShiftSteps = cumulativeSteps
        )
        tvAntiLie3.text = if (roomVerdict.allowed) {
            "✅ Room-Sleep Guard: ${roomVerdict.reason}"
        } else {
            "🚶 ${roomVerdict.reason}"
        }

        val inFinalWindow = GatePunchTrigger.isInExitWindow(activeShift) ||
            FullShiftLedgerEngine.isInFinal40MinuteCommitWindow(activeShift)
        tvAntiLie4.text = if (punchMode == GatePunchTrigger.MODE_IN) {
            "✅ Silicon Shift Clock: Ready to lock IN time"
        } else {
            val prefs = getSharedPreferences("auto_hajri_v12_antilie", Context.MODE_PRIVATE)
            val inWall = prefs.getLong("in_wall_ms", 0L)
            val inElapsed = prefs.getLong("in_elapsed_ms", 0L)
            val cv = AntiLieGuard.verifyClockIntegrity(
                inWall, inElapsed, System.currentTimeMillis(), SystemClock.elapsedRealtime(), inFinalWindow
            )
            if (cv.allowed) "✅ ${cv.reason}" else "⏳ ${cv.reason}"
        }
    }

    private fun attemptPunchAction() {
        val cfg = store.getConfig()
        val loc = latestLocation
        if (loc == null) {
            Toast.makeText(this, "Waiting for live GPS lock — please hold 2 seconds.", Toast.LENGTH_SHORT).show()
            return
        }
        val shiftKey = "${dutyDate}_$activeShift"
        val inSteps = AntiLieGuard.getPunchInBootSteps(this, shiftKey)
        val cumulativeSteps = if (latestBootSteps > 0 && inSteps > 0 && latestBootSteps >= inSteps) {
            latestBootSteps - inSteps
        } else popupWalkSteps

        if (punchMode == GatePunchTrigger.MODE_IN) {
            val locVerdict = AntiLieGuard.verifyLocationForPunch(
                latestDistanceMeters, latestAccuracyMeters, latestIsMock, cfg.radiusMeters
            )
            if (!locVerdict.allowed) {
                HindiVoiceAnnouncer.playOnceMaxLoud(
                    this,
                    if (locVerdict.isMock) R.raw.v12_warn_clock_tamper else R.raw.v12_warn_outside
                )
                Toast.makeText(this, locVerdict.reason, Toast.LENGTH_LONG).show()
                return
            }
            val roomVerdict = AntiLieGuard.verifyRoomSleepGuard(
                isRoomResidentOrNearRoomPin = isNearRoomPin,
                isPunchOut = false,
                livePopupSteps = popupWalkSteps,
                cumulativeShiftSteps = cumulativeSteps
            )
            if (!roomVerdict.allowed) {
                HindiVoiceAnnouncer.playOnceMaxLoud(this, R.raw.v12_warn_room_guard)
                Toast.makeText(this, roomVerdict.reason, Toast.LENGTH_LONG).show()
                return
            }
            AntiLieGuard.recordPunchInClock(
                context = this,
                shiftKey = shiftKey,
                bootSteps = latestBootSteps
            )
            val (_, msg) = store.recordVerifiedGatePunchIn(activeShift, dutyDate, latestDistanceMeters)
            punchCompleted = true
            HindiVoiceAnnouncer.playOnceMaxLoud(this, R.raw.v12_thank_you_in)
            NotificationHelper.clearGatePunchPrompt(this)
            AutoHajriForegroundService.syncLiveNotification(this)
            Toast.makeText(this, "✅ $msg", Toast.LENGTH_LONG).show()
            finish()
        } else {
            val inFinalWindow = GatePunchTrigger.isInExitWindow(activeShift) ||
                FullShiftLedgerEngine.isInFinal40MinuteCommitWindow(activeShift)
            val verdict = AntiLieGuard.evaluatePunchOut(
                context = this,
                shiftKey = shiftKey,
                distanceMeters = latestDistanceMeters,
                accuracyMeters = latestAccuracyMeters,
                isMock = latestIsMock,
                configuredRadiusMeters = cfg.radiusMeters,
                isRoomResidentOrNearRoomPin = isNearRoomPin,
                livePopupSteps = popupWalkSteps,
                cumulativeShiftSteps = cumulativeSteps,
                inOfficialFinalWindow = inFinalWindow
            )
            if (!verdict.allowed) {
                val warnRes = when (verdict.failureCode) {
                    "ROOM_SLEEP_BLOCKED" -> R.raw.v12_warn_room_guard
                    "OUTSIDE_ZONE" -> R.raw.v12_warn_outside
                    else -> R.raw.v12_warn_clock_tamper
                }
                HindiVoiceAnnouncer.playOnceMaxLoud(this, warnRes)
                Toast.makeText(this, "🚫 ${verdict.reason}", Toast.LENGTH_LONG).show()
                return
            }
            val (_, msg) = store.recordVerifiedGatePunchOut(activeShift, dutyDate, latestDistanceMeters)
            AntiLieGuard.clearPunchClock(this)
            punchCompleted = true
            HindiVoiceAnnouncer.playOnceMaxLoud(this, R.raw.v12_thank_you_out)
            NotificationHelper.clearGatePunchPrompt(this)
            AutoHajriForegroundService.syncLiveNotification(this)
            Toast.makeText(this, "🎉 $msg", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_STEP_DETECTOR -> {
                popupWalkSteps += 1
                refreshChecklistUi()
            }
            Sensor.TYPE_STEP_COUNTER -> {
                val raw = event.values.firstOrNull()?.toInt() ?: 0
                if (raw > 0) {
                    if (latestBootSteps > 0 && raw > latestBootSteps && popupWalkSteps == 0) {
                        popupWalkSteps += (raw - latestBootSteps).coerceAtMost(5)
                    }
                    latestBootSteps = raw
                    refreshChecklistUi()
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onDestroy() {
        if (!punchCompleted) HindiVoiceAnnouncer.stopAll(this)
        runCatching { fusedClient.removeLocationUpdates(locationCallback) }
        runCatching { sensorManager?.unregisterListener(this) }
        super.onDestroy()
    }
}
