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
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import android.content.Context
import android.location.LocationManager
import androidx.activity.result.IntentSenderRequest
import com.google.android.gms.common.api.ResolvableApiException
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.LocationSettingsRequest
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
    private var manualDeveloperToggle: Boolean? = null
    private var flipHideDatesMode: Boolean = true
    private var revealedFlipDateStr: String? = null
    private var physicalCardView: PhysicalHajriCardView? = null
    private var pendingSelfieDateStr: String? = null
    private var pendingSelfieSlot: Int = 1
    private var pendingSelfieFile: java.io.File? = null
    private val takeMachineSelfieLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val dStr = pendingSelfieDateStr
        val rawF = pendingSelfieFile
        val slot = pendingSelfieSlot
        val hasFile = rawF != null && rawF.exists() && rawF.length() > 0L
        if ((res.resultCode == android.app.Activity.RESULT_OK || hasFile) && dStr != null && hasFile && rawF != null) {
            MachineSelfieManager.finalizeCapturedSelfie(this, store, dStr, slot, rawF) { entry ->
                if (entry != null) {
                    Toast.makeText(this, "Selfie $slot saved • ${entry.timestampText}", Toast.LENGTH_SHORT).show()
                    renderCalendar()
                    val isToday = (dStr == store.todayStr())
                    MachineSelfieManager.showSelfieProofWindow(this, dStr, allowCapture = isToday) { nextSlot ->
                        if (isToday) launchMachineSelfieCapture(dStr, nextSlot)
                    }
                }
            }
        }
    }

    private fun launchMachineSelfieCapture(dateStr: String, slot: Int) {
        if (dateStr != store.todayStr()) return
        val (rawFile, uri) = MachineSelfieManager.prepareCaptureFile(this, dateStr, slot)
        pendingSelfieDateStr = dateStr
        pendingSelfieSlot = slot
        pendingSelfieFile = rawFile
        runCatching {
            val camIntent = Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(android.provider.MediaStore.EXTRA_OUTPUT, uri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra("android.intent.extras.CAMERA_FACING", 1)
                putExtra("android.intent.extras.LENS_FACING_FRONT", 1)
                putExtra("android.intent.extra.USE_FRONT_CAMERA", true)
                putExtra("camerafacing", "front")
                putExtra("previous_mode", "front")
            }
            takeMachineSelfieLauncher.launch(camIntent)
        }.onFailure {
            Toast.makeText(this, "Camera unavailable on this device", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleSelfiePromptIntent(inIntent: Intent?) {
        if (inIntent?.getBooleanExtra("extra_open_ota_dialog", false) == true) {
            inIntent.removeExtra("extra_open_ota_dialog")
            hasPromptedOtaThisSession = false
            checkForOtaUpdateAutomatically(manualCheck = true)
            return
        }
        val slot = inIntent?.getIntExtra(MachineSelfieDwellReceiver.EXTRA_OPEN_SELFIE_SLOT, 0) ?: 0
        if (slot == 1 || slot == 2) {
            val dStr = inIntent?.getStringExtra(MachineSelfieDwellReceiver.EXTRA_OPEN_SELFIE_DATE)
                ?.ifBlank { store.todayStr() } ?: store.todayStr()
            inIntent?.removeExtra(MachineSelfieDwellReceiver.EXTRA_OPEN_SELFIE_SLOT)
            launchMachineSelfieCapture(dStr, slot)
        }
    }

    private fun showCardMonthPickerDialog() {
        val labels = mutableListOf<String>()
        val pairs = mutableListOf<Pair<Int, Int>>()
        val cal = Calendar.getInstance()
        val fmt = SimpleDateFormat("MMMM yyyy", Locale.US)
        for (i in 0 until 12) {
            labels.add(fmt.format(cal.time))
            pairs.add(cal.get(Calendar.YEAR) to cal.get(Calendar.MONTH))
            cal.add(Calendar.MONTH, -1)
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Select Month")
            .setItems(labels.toTypedArray()) { _, which ->
                val (y, m) = pairs[which]
                viewYear = y
                viewMonth = m
                selectedDateStr = ""
                renderCalendar()
            }
            .show()
    }
    private var hasPromptedOtaThisSession: Boolean = false
    private var hasTriggeredWorkerAutoSetup: Boolean = false
    private var pendingOtaInfo: OtaVersionInfo? = null
    private var masterDashboard: MasterDashboardHost? = null
    private var masterExecutiveModeActive: Boolean = true
    private val bgEvalExecutor get() = SHARED_BG_EXECUTOR
    private val uiSyncCallback: () -> Unit = {
        if (!isFinishing && !isDestroyed) {
            refreshAll()
        }
    }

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

    private val gpsEnableLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            Toast.makeText(this, "GPS Chalu ho gaya! Ab duty location lock ho rahi hai…", Toast.LENGTH_SHORT).show()
            if (!store.getConfig().isSet && GeofenceHelper.hasRequiredLocationPermissions(this)) {
                captureAndSaveDutySpot()
            } else {
                probeLiveDistanceRadar()
            }
        } else {
            Toast.makeText(this, "Auto Hajri ke liye phone ka GPS chalu karna zaroori hai", Toast.LENGTH_LONG).show()
        }
        refreshAll()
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
        val restoredCount = PermanentHajriVault.restoreIfNeeded(this)
        if (restoredCount > 0) {
            Toast.makeText(this, "Purani $restoredCount Hajri & GPS auto-restore ho gayi!", Toast.LENGTH_LONG).show()
        }
        FirebaseSyncManager.get(this).restoreFromCloudIfNeeded { cloudRecs, _ ->
            if (cloudRecs > 0) {
                Toast.makeText(this, "Firebase Cloud se $cloudRecs purani Hajri auto-restore ho gayi!", Toast.LENGTH_LONG).show()
                refreshAll()
            }
            SmartOnboardingDialog.showSmartProfileOnboardingIfNeeded(this, store) {
                refreshAll()
            }
        }
        val backdrop = findViewById<android.widget.FrameLayout>(R.id.backdropOverlay)
        backdrop.setOnClickListener {
            if (!BuildConfig.IS_MASTER_APP || !masterExecutiveModeActive) {
                finish()
            }
        }
        selectedDateStr = ""

        // Register unique phone installation & daily active heartbeat in background
        InstallTelemetryManager.reportInstallAndDailyActiveIfNeeded(this)

        val isMaster = BuildConfig.IS_MASTER_APP
        val tvTitle = findViewById<TextView>(R.id.tvAppTitle)
        tvTitle.text = if (isMaster) "Auto Hajri 👑" else "Auto Hajri"

        var devTapCount = 0
        var lastDevTapMs = 0L
        tvTitle.setOnClickListener {
            val now = System.currentTimeMillis()
            if (now - lastDevTapMs > 2000L) devTapCount = 0
            lastDevTapMs = now
            devTapCount++
            if (devTapCount >= 5) {
                devTapCount = 0
                toggleDeveloperDrawer()
            }
        }

        // Tapping the top status pill badge:
        // - If an OTA update is ready, launches the update dialog immediately.
        // - In Master APK: toggles the Master Console & Live Install Tracker.
        // - In Worker APK: opens a compact popup menu (NEVER expands full-screen dev drawer!).
        findViewById<TextView>(R.id.tvAutoGuardBadge).setOnClickListener {
            val ota = pendingOtaInfo
            if (ota != null && !isMaster) {
                AutoUpdateManager.showUpdateDialog(this, ota)
            } else if (isMaster) {
                masterExecutiveModeActive = true
                val backdrop = findViewById<android.widget.FrameLayout>(R.id.backdropOverlay)
                applyMasterModeLayout(backdrop, backdrop.getChildAt(0))
            } else {
                showWorkerQuickSetupDialog()
            }
        }

        findViewById<MaterialButton>(R.id.btnRefreshInstalls).setOnClickListener {
            refreshMasterInstallAnalytics(showToast = true)
        }

        findViewById<MaterialButton>(R.id.btnShareWorkerApk).setOnClickListener {
            shareWorkerApkDownloadLink()
        }

        findViewById<MaterialButton>(R.id.btnPermissionCoachPill)?.setOnClickListener {
            AppHealthManager.showManagerSheet(this, store) { refreshAll() }
        }
        findViewById<TextView>(R.id.btnFlipView).setOnClickListener {
            flipHideDatesMode = !flipHideDatesMode
            if (flipHideDatesMode) revealedFlipDateStr = null
            val btn = findViewById<TextView>(R.id.btnFlipView)
            btn.text = if (flipHideDatesMode) "⇄ Dates" else "⇄ Dots"
            btn.setBackgroundResource(if (flipHideDatesMode) R.drawable.bg_pill_indigo else R.drawable.bg_pill_slate)
            btn.setTextColor(Color.parseColor(if (flipHideDatesMode) "#3730A3" else "#334155"))
            renderCalendar()
        }

        NotificationHelper.ensureChannels(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            runCatching { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 901) }
        }
        // V11.36: Zero-Miss Auto P & Auto A — restore lightweight OS-scheduled workers, shift boundary alarms & geofences (Worker APK only)
        if (!BuildConfig.IS_MASTER_APP) {
            runCatching { GuardianWorker.schedule(applicationContext) }
            runCatching { AutoAbsentWorker.schedule(applicationContext) }
            runCatching { SyncFlushWorker.schedule(applicationContext) }
            runCatching { ShiftBoundaryAlarmReceiver.scheduleNextBoundaryPulse(applicationContext) }
            runCatching { reRegisterGeofenceIfConfigured() }
            runCatching { MachineSelfieDwellReceiver.registerOneHourCompanyDwell(this, store) }
        }
        AutoUpdateManager.schedulePeriodicOtaCheck(this)
        MachineSelfieManager.cleanupExpiredSelfies(this, 60)
        window.decorView.post { handleSelfiePromptIntent(intent) }
        // V11.27 Frosted Dark Glass: strong live blur + gentle dim so home-screen icons never strain eyes
        runCatching {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.attributes = window.attributes.apply { dimAmount = 0.55f }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                window.attributes = window.attributes.apply { blurBehindRadius = 56 }
                window.setBackgroundBlurRadius(56)
            }
        }

        findViewById<MaterialButton>(R.id.btnSetCurrentGps).setOnClickListener {
            ensurePermissionsAndRun {
                captureAndSaveDutySpot()
            }
        }

        findViewById<MaterialButton>(R.id.btnManualLocation).setOnClickListener {
            showManualLocationDialog()
        }

        findViewById<MaterialButton>(R.id.btnProtectionSettings).setOnClickListener {
            showProtectionSettingsDialog()
        }

        findViewById<MaterialButton>(R.id.btnBatteryShield).setOnClickListener {
            requestBatteryOptimizationWhitelistIfNeeded(forcePrompt = true)
        }

        findViewById<MaterialButton>(R.id.btnPrevMonth).setOnClickListener {
            if (physicalCardView != null) {
                physicalCardView?.triggerAnimatedFlip(-1)
            } else {
                viewMonth--
                if (viewMonth < 0) {
                    viewMonth = 11
                    viewYear--
                }
                renderCalendar()
            }
        }

        findViewById<MaterialButton>(R.id.btnNextMonth).setOnClickListener {
            if (physicalCardView != null) {
                physicalCardView?.triggerAnimatedFlip(1)
            } else {
                viewMonth++
                if (viewMonth > 11) {
                    viewMonth = 0
                    viewYear++
                }
                renderCalendar()
            }
        }

        if (BuildConfig.IS_MASTER_APP) {
            setupMasterExecutiveOverlay()
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (BuildConfig.IS_MASTER_APP && !masterExecutiveModeActive && masterDashboard != null) {
                    masterExecutiveModeActive = true
                    val bDrop = findViewById<android.widget.FrameLayout>(R.id.backdropOverlay)
                    applyMasterModeLayout(bDrop, bDrop.getChildAt(0))
                    return
                }
                if (masterDashboard?.handleBackPress() == true) {
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })
        refreshAll()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSelfiePromptIntent(intent)
        handleMasterNotificationIntent(intent)
    }

    private fun handleMasterNotificationIntent(intent: Intent?) {
        if (intent == null || !BuildConfig.IS_MASTER_APP) return
        if (intent.getBooleanExtra("open_switch_my_company", false)) {
            val lat = intent.getDoubleExtra("switch_lat", 0.0)
            val lng = intent.getDoubleExtra("switch_lng", 0.0)
            val hint = intent.getStringExtra("switch_name_hint").orEmpty()
            intent.removeExtra("open_switch_my_company")
            masterDashboard?.openSwitchMyCompanySheet(lat, lng, hint)
            return
        }
        val focusId = intent.getStringExtra("focus_worker_id").orEmpty()
        if (focusId.isNotBlank()) {
            intent.removeExtra("focus_worker_id")
            masterDashboard?.focusWorkerById(focusId)
        }
    }

    override fun onDestroy() {
        masterDashboard?.onDestroy()
        super.onDestroy()
    }

    private fun setupMasterExecutiveOverlay() {
        val backdrop = findViewById<android.widget.FrameLayout>(R.id.backdropOverlay)
        val popupCard = backdrop.getChildAt(0)
        val dash = MasterDashboardFactory.create(
            activity = this,
            store = store,
            onSwitchToCalendarPopup = {
                masterExecutiveModeActive = false
                applyMasterModeLayout(backdrop, popupCard)
            },
            onOpenGeofenceRules = { showProtectionSettingsDialog() },
            onLockGps = { ensurePermissionsAndRun { captureAndSaveDutySpot() } },
            onSetLatLng = { showManualLocationDialog() },
            onOpenRoomGuard = { showCompanyRoomResidentDialog() },
            onRunHabitAiDiag = { runLiveEnvironmentDiagnosticTest() },
            onCheckOtaUpdate = { checkForOtaUpdateAutomatically(manualCheck = true) }
        )
        masterDashboard = dash ?: return
        val dashView = dash.buildRootView().apply {
            tag = "MASTER_EXEC_VIEW"
        }
        backdrop.addView(dashView)
        applyMasterModeLayout(backdrop, popupCard)
        dashView.post { handleMasterNotificationIntent(intent) }
    }

    private fun applyMasterModeLayout(backdrop: android.widget.FrameLayout, popupCard: View?) {
        val dashView = backdrop.findViewWithTag<View>("MASTER_EXEC_VIEW")
        if (BuildConfig.IS_MASTER_APP && masterExecutiveModeActive && dashView != null) {
            backdrop.setPadding(0, 0, 0, 0)
            backdrop.setBackgroundColor(Color.parseColor("#F4F6FB"))
            popupCard?.visibility = View.GONE
            dashView.visibility = View.VISIBLE
            masterDashboard?.renderCurrentTab()
        } else {
            val p = dp(14)
            backdrop.setPadding(p, p, p, p)
            backdrop.setBackgroundColor(Color.parseColor("#66090D16"))
            dashView?.visibility = View.GONE
            popupCard?.visibility = View.VISIBLE
        }
    }

    override fun onResume() {
        super.onResume()
        // V11.24: Pure on-demand foreground only — zero background service, alarms, or geofences
        FirebaseSyncManager.get(this).registerUiSyncListener(uiSyncCallback)
        FirebaseSyncManager.get(this).startRealtimeListener()
        // V11.13: Act on Master's In-App Remote Reminder (Update / Fix Health / Fix Phone)
        if (!BuildConfig.IS_MASTER_APP) {
            val nudge = FirebaseSyncManager.get(this).consumePendingRemoteNudge()
            MachineSelfieManager.fetchAndCacheRulesForWorker(this, FirebaseSyncManager.get(this).deviceId()) { renderCalendar() }
        MachineSelfieManager.checkPendingMasterSelfieRequest(this, store) { reqDate, reqSlot ->
                if (!isFinishing && !isDestroyed) {
                    launchMachineSelfieCapture(reqDate, reqSlot)
                }
            }
            if (nudge != null) {
                val (nType, _, _) = nudge
                window.decorView.postDelayed({
                    if (!isFinishing && !isDestroyed) {
                        when (nType) {
                            "UPDATE" -> checkForOtaUpdateAutomatically(manualCheck = true)
                            "FIX_PHONE" -> SmartOnboardingDialog.showSmartProfileOnboardingIfNeeded(this, store, forceEdit = true) { refreshAll() }
                            else -> AppHealthManager.showManagerSheet(this, store) { refreshAll() }
                        }
                    }
                }, 700L)
            }
        }
        if (!BuildConfig.IS_MASTER_APP) {
            WorkerVoicePromptManager.runCardOpenChecks(this, store) { refreshAll() }
            // V11.36: On-Open Catch-Up Sweep for any missed Auto A past days + live Auto P evaluation
            val appCtx = applicationContext
            Thread {
                runCatching {
                    FullShiftLedgerEngine.finalizeCompletedShiftLedgersIfEligible(appCtx, store)
                    AutoAbsentWorker.verifyContinuousShiftRollover(appCtx)
                    AutoAbsentWorker.checkPastDaysAbsent(appCtx)
                    ShiftBoundaryAlarmReceiver.scheduleNextBoundaryPulse(appCtx)
                    if (store.getConfig().isSet) {
                        ActiveDwellVerificationWorker.triggerImmediateCheck(appCtx)
                    }
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) refreshAll()
                }
            }.start()
        }
        checkForOtaUpdateAutomatically()
        refreshAll()
    }

    override fun onPause() {
        super.onPause()
        WorkerVoicePromptManager.stopSpeaking()
        FirebaseSyncManager.get(this).stopRealtimeListener()
        FirebaseSyncManager.get(this).unregisterUiSyncListener(uiSyncCallback)
    }

    private fun checkForOtaUpdateAutomatically(manualCheck: Boolean = false) {
        AutoUpdateManager.checkForUpdate(
            this,
            onUpdateAvailable = { info ->
                pendingOtaInfo = info
                refreshAll()
                if (manualCheck || !hasPromptedOtaThisSession) {
                    hasPromptedOtaThisSession = true
                    AutoUpdateManager.showUpdateDialog(this, info)
                }
            },
            onNoUpdate = {
                if (manualCheck) {
                    Toast.makeText(
                        this,
                        "App is up to date (v${BuildConfig.VERSION_NAME})",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        )
    }

    /**
     * Compact popup menu for Worker App so the Worker App NEVER expands into a full-screen interface.
     */
    private fun showWorkerQuickSetupDialog() {
        val dutyPrefs = getSharedPreferences("auto_hajri_pro_prefs", Context.MODE_PRIVATE)
        if (!BuildConfig.IS_MASTER_APP && dutyPrefs.getBoolean("worker_settings_locked_by_master", false)) {
            Toast.makeText(
                this,
                "🔒 Aapki GPS aur Attendance settings Master Admin ne set aur lock kar di hain (100% Automatic).",
                Toast.LENGTH_LONG
            ).show()
            checkForOtaUpdateAutomatically(manualCheck = true)
            return
        }
        val cfg = store.getConfig()
        val locStatus = if (cfg.isSet) {
            String.format(Locale.US, "Locked (%.5f, %.5f)", cfg.lat, cfg.lng)
        } else {
            "Not Set Yet"
        }
        val roomMode = CompanyRoomGuard.modeDisplayName(this)
        val prof = FirebaseSyncManager.get(this).getLocalProfile()
        val items = arrayOf(
            "📍 Lock Work Floor GPS ($locStatus)",
            "👤 Profile: ${prof.name} (${prof.companyName.ifBlank { "Set Company" }})",
            "🏠 Living in Company Room? ($roomMode)",
            "🧭 Enter Company Lat / Lng Coordinates",
            "🛡 Enable 24x7 Battery Doze Shield",
            "⬇ Check for App Update (v${BuildConfig.VERSION_NAME})"
        )
        AlertDialog.Builder(this)
            .setTitle("Auto Hajri Quick Setup")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> ensurePermissionsAndRun { captureAndSaveDutySpot() }
                    1 -> SmartOnboardingDialog.showSmartProfileOnboardingIfNeeded(this, store, forceEdit = true) { refreshAll() }
                    2 -> showCompanyRoomResidentDialog()
                    3 -> showManualLocationDialog()
                    4 -> requestBatteryOptimizationWhitelistIfNeeded(forcePrompt = true)
                    5 -> checkForOtaUpdateAutomatically(manualCheck = true)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    /**
     * Solves false hajri / false Double PP for workers who live inside the company room/quarters.
     */
    @SuppressLint("MissingPermission")
    private fun showCompanyRoomResidentDialog() {
        val roomCfg = CompanyRoomGuard.getConfig(this)
        val roomPinText = if (roomCfg.hasRoomPin) {
            String.format(Locale.US, "Locked (%.5f, %.5f)", roomCfg.roomLat, roomCfg.roomLng)
        } else {
            "Not Set"
        }
        val options = arrayOf(
            "🎙 Smart AI Mode: 3s Mic Machine-Noise FFT + 4 Physics Sensors (Auto Both Shifts)",
            "☀ Company Room Resident: Day Shift Only + AI Mic Guard (Ignore Night Sleep)",
            "☾ Company Room Resident: Night Shift Only + AI Mic Guard (Ignore Day Sleep)",
            "🏠 Lock Current GPS as My Company Room (Rest Ignore Spot: $roomPinText)",
            "🔬 Run Live 3-Second Machine Noise & Room Physics Test Now",
            "🚶 Outside Commuter (Standard GPS Only — No Room Filter)"
        )
        AlertDialog.Builder(this)
            .setTitle("🏠 Company Room & Machine-Noise AI Shield")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        ensurePermissionsAndRun {
                            CompanyRoomGuard.setResidentMode(this, CompanyRoomGuard.MODE_RESIDENT_SMART_AI)
                            Toast.makeText(this, "🎙 Smart AI Machine-Noise FFT + Physics Room Guard Activated!", Toast.LENGTH_LONG).show()
                            refreshAll()
                        }
                    }
                    1 -> {
                        ensurePermissionsAndRun {
                            CompanyRoomGuard.setResidentMode(this, CompanyRoomGuard.MODE_RESIDENT_DAY_ONLY)
                            Toast.makeText(this, "☀ Day-Only + AI Mic Guard Active: Night sleep in room ignored!", Toast.LENGTH_LONG).show()
                            refreshAll()
                        }
                    }
                    2 -> {
                        ensurePermissionsAndRun {
                            CompanyRoomGuard.setResidentMode(this, CompanyRoomGuard.MODE_RESIDENT_NIGHT_ONLY)
                            Toast.makeText(this, "☾ Night-Only + AI Mic Guard Active: Day sleep in room ignored!", Toast.LENGTH_LONG).show()
                            refreshAll()
                        }
                    }
                    3 -> {
                        ensurePermissionsAndRun {
                            val fused = LocationServices.getFusedLocationProviderClient(this)
                            fused.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
                                .addOnSuccessListener { loc ->
                                    if (loc != null) {
                                        CompanyRoomGuard.saveRoomExclusionSpot(this, loc.latitude, loc.longitude, 28f)
                                        if (CompanyRoomGuard.getConfig(this).mode == CompanyRoomGuard.MODE_NORMAL_COMMUTER) {
                                            CompanyRoomGuard.setResidentMode(this, CompanyRoomGuard.MODE_RESIDENT_SMART_AI)
                                        }
                                        Toast.makeText(
                                            this,
                                            "🏠 Company Room Rest Spot Locked + AI Mic Guard enabled!",
                                            Toast.LENGTH_LONG
                                        ).show()
                                        refreshAll()
                                    } else {
                                        Toast.makeText(this, "Could not read Room GPS. Step near room window and retry.", Toast.LENGTH_LONG).show()
                                    }
                                }
                        }
                    }
                    4 -> {
                        ensurePermissionsAndRun {
                            runLiveEnvironmentDiagnosticTest()
                        }
                    }
                    5 -> {
                        CompanyRoomGuard.setResidentMode(this, CompanyRoomGuard.MODE_NORMAL_COMMUTER)
                        CompanyRoomGuard.clearRoomExclusionSpot(this)
                        Toast.makeText(this, "Standard Outside Commuter Mode active", Toast.LENGTH_SHORT).show()
                        refreshAll()
                    }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun runLiveEnvironmentDiagnosticTest() {
        Toast.makeText(this, "🧠 Analyzing 10-Sensor Personal Habit & Work Cluster…", Toast.LENGTH_SHORT).show()
        SHARED_BG_EXECUTOR.execute {
            val res = WorkEnvironmentClassifier.analyzeEnvironment(this, store, null)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val verdict = if (res.isWorkFloorConfirmed) "✅ PERSONAL WORK CLUSTER CONFIRMED" else "🛌 PERSONAL ROOM / REST CLUSTER DETECTED"
                val msg = "$verdict\n" +
                    "Contrastive Score: ${res.score} / 100 (Pass >= ${WorkEnvironmentClassifier.PASS_THRESHOLD})\n" +
                    String.format(Locale.US, "• Work Cluster Match: %.0f%% | Room Cluster Match: %.0f%%\n", res.workClusterSimilarity * 100.0, res.restClusterSimilarity * 100.0) +
                    "• Top Auto-Learned Sensor Weights: ${res.topDiscriminantSensors}\n" +
                    "• Relocation Spike: ${if (res.relocationSpikeDetected) "YES (Entered Floor)" else "Steady"}\n" +
                    String.format(Locale.US, "• Motor EM Field: %.1f µT (Jitter %.2f µT)\n", res.magneticMicroTesla, res.magneticJitter) +
                    String.format(Locale.US, "• Posture Tilt: %.1f° | Floor Vib RMS: %.3f m/s²\n", res.tiltDegrees, res.vibrationRms) +
                    String.format(Locale.US, "• Light: %.0f lux | Pocket: %s | Temp: %.1f°C (%s)", res.lightLux, if (res.isInPocketProximity) "IN POCKET" else "OPEN", res.batteryTempC, if (res.isCharging) "Charging" else "Battery")

                AlertDialog.Builder(this)
                    .setTitle("🧠 Per-Worker Adaptive Habit AI Report")
                    .setMessage(msg)
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
    }

    private fun toggleDeveloperDrawer() {
        val devBox = findViewById<View>(R.id.devOptionsContainer)
        val show = devBox.visibility != View.VISIBLE
        manualDeveloperToggle = show
        applyDeveloperVisibility(show)
        if (show && BuildConfig.IS_MASTER_APP) {
            refreshMasterInstallAnalytics(showToast = false)
        }
        val msg = when {
            !show -> "Clean Calendar Mode Active"
            BuildConfig.IS_MASTER_APP -> "👑 Master Console & Live Install Tracker Unlocked"
            else -> "Duty GPS Setup Unlocked"
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun applyDeveloperVisibility(show: Boolean) {
        val isMaster = BuildConfig.IS_MASTER_APP
        // Worker App NEVER opens full screen automatically; ONLY opens when card title is tapped 5 times
        val vis = if (show) View.VISIBLE else View.GONE
        val masterVis = if (show && isMaster) View.VISIBLE else View.GONE
        findViewById<View>(R.id.devOptionsContainer).visibility = vis
        findViewById<View>(R.id.llHeaderRadarStrip).visibility = vis
        findViewById<View>(R.id.tvGuardianHealth).visibility = vis
        findViewById<View>(R.id.cardMasterAnalytics).visibility = masterVis
        findViewById<View>(R.id.btnProtectionSettings).visibility = masterVis

        // V11.22 Pure Transparent Floating Card Mode:
        // When hidden (normal Worker launch), hide ALL extra chrome so ONLY the real pink Hajri Card floats on screen!
        val backdrop = findViewById<android.widget.FrameLayout>(R.id.backdropOverlay)
        val popupCard = backdrop.getChildAt(0) as? com.google.android.material.card.MaterialCardView
        val gridContainer = findViewById<View>(R.id.calendarGridContainer)
        val innerList = gridContainer?.parent as? android.view.ViewGroup
        if (popupCard != null && innerList != null && (!isMaster || !masterExecutiveModeActive)) {
            val scrollView = popupCard.getChildAt(0)
            if (!show) {
                backdrop.setBackgroundColor(android.graphics.Color.parseColor("#B80B0E14"))
                backdrop.setPadding(0, 0, 0, 0)
                popupCard.setCardBackgroundColor(android.graphics.Color.TRANSPARENT)
                popupCard.cardElevation = 0f
                popupCard.strokeWidth = 0
                popupCard.layoutParams = popupCard.layoutParams.apply { height = android.view.ViewGroup.LayoutParams.MATCH_PARENT }
                scrollView?.layoutParams = scrollView?.layoutParams?.apply { height = android.view.ViewGroup.LayoutParams.MATCH_PARENT }
                innerList.layoutParams = innerList.layoutParams.apply { height = android.view.ViewGroup.LayoutParams.MATCH_PARENT }
                gridContainer?.layoutParams = gridContainer?.layoutParams?.apply { height = android.view.ViewGroup.LayoutParams.MATCH_PARENT }
                physicalCardView?.layoutParams = physicalCardView?.layoutParams?.apply { height = android.view.ViewGroup.LayoutParams.MATCH_PARENT }
                innerList.setPadding(0, 0, 0, 0)
                for (i in 0 until innerList.childCount) {
                    val ch = innerList.getChildAt(i)
                    ch.visibility = if (ch.id == R.id.calendarGridContainer) View.VISIBLE else View.GONE
                }
            } else {
                val pad14 = (14 * resources.displayMetrics.density).toInt()
                val pad12 = (12 * resources.displayMetrics.density).toInt()
                backdrop.setBackgroundColor(android.graphics.Color.parseColor("#66090D16"))
                backdrop.setPadding(pad14, pad14, pad14, pad14)
                popupCard.setCardBackgroundColor(android.graphics.Color.WHITE)
                popupCard.cardElevation = 12f * resources.displayMetrics.density
                popupCard.strokeWidth = (1 * resources.displayMetrics.density).toInt()
                popupCard.layoutParams = popupCard.layoutParams.apply { height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT }
                scrollView?.layoutParams = scrollView?.layoutParams?.apply { height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT }
                innerList.layoutParams = innerList.layoutParams.apply { height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT }
                gridContainer?.layoutParams = gridContainer?.layoutParams?.apply { height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT }
                physicalCardView?.layoutParams = physicalCardView?.layoutParams?.apply { height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT }
                innerList.setPadding(pad12, pad12, pad12, pad12)
                for (i in 0 until innerList.childCount) {
                    val ch = innerList.getChildAt(i)
                    if (ch.id != R.id.cardMasterAnalytics && ch.id != R.id.btnProtectionSettings) {
                        ch.visibility = View.VISIBLE
                    }
                }
            }
            popupCard.requestLayout()
        }
    }

    private fun bindMasterInstallStats(stats: MasterInstallStats) {
        if (!BuildConfig.IS_MASTER_APP) return
        findViewById<TextView>(R.id.tvMasterUniqueInstalls).text = stats.workerUniqueInstalls.toString()
        findViewById<TextView>(R.id.tvMasterActiveToday).text = stats.activeToday.toString()
        findViewById<TextView>(R.id.tvMasterGithubDownloads).text = stats.githubTotalDownloads.toString()
        val liveTag = findViewById<TextView>(R.id.tvMasterLiveBadge)
        liveTag.text = if (stats.isLive) "● LIVE CLOUD" else "● CACHED"
        findViewById<TextView>(R.id.tvMasterSyncStatus).text =
            "All Phones (Master+Worker): ${stats.totalUniqueInstalls}  •  Worker APK DLs: ${stats.githubWorkerDownloads}  •  Synced: ${stats.lastSyncedTime}"
    }

    private fun refreshMasterInstallAnalytics(showToast: Boolean = false) {
        if (!BuildConfig.IS_MASTER_APP) return
        bindMasterInstallStats(InstallTelemetryManager.getCachedStats(this))
        findViewById<TextView>(R.id.tvMasterLiveBadge).text = "↻ SYNCING…"
        InstallTelemetryManager.fetchMasterInstallStats(this) { freshStats ->
            bindMasterInstallStats(freshStats)
            if (showToast) {
                Toast.makeText(
                    this,
                    "Live Installs: ${freshStats.workerUniqueInstalls} Workers | ${freshStats.githubTotalDownloads} GitHub Downloads",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun shareWorkerApkDownloadLink() {
        val shareText = "Auto Hajri Pro (100% Automatic GPS Attendance App) yahan se download aur install karein:\n" +
            InstallTelemetryManager.WORKER_APK_DIRECT_URL
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Auto Hajri Pro Worker APK")
            putExtra(Intent.EXTRA_TEXT, shareText)
        }
        startActivity(Intent.createChooser(intent, "Share Worker APK Link via"))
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

    private fun isDeviceLocationEnabled(): Boolean {
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return runCatching {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }.getOrDefault(false)
    }

    private fun promptEnableDeviceGpsSwitch(onAlreadyOn: (() -> Unit)? = null) {
        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 10_000L).build()
        val settingsReq = LocationSettingsRequest.Builder()
            .addLocationRequest(req)
            .setAlwaysShow(true)
            .build()
        LocationServices.getSettingsClient(this)
            .checkLocationSettings(settingsReq)
            .addOnSuccessListener {
                onAlreadyOn?.invoke()
            }
            .addOnFailureListener { ex ->
                if (ex is ResolvableApiException) {
                    runCatching {
                        gpsEnableLauncher.launch(IntentSenderRequest.Builder(ex.resolution).build())
                    }
                } else {
                    runCatching {
                        startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                    }
                }
            }
    }

    private fun ensurePermissionsAndRun(onReady: () -> Unit) {
        afterPermissionAction = onReady
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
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
                    bgEvalExecutor.execute {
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
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                refreshAll()
                            }
                        }
                    }
                }
            }
    }

    /**
     * Fix 3: Relaxed indoor GPS accuracy limit (up to 200m) + balanced-power fallback
     * so locking work location inside a metal factory shed or office never fails.
     */
    @SuppressLint("MissingPermission")
    private fun captureAndSaveDutySpot() {
        Toast.makeText(this, "Locking your Work Location + Indoor Wi-Fi Anchor…", Toast.LENGTH_SHORT).show()
        val fused = LocationServices.getFusedLocationProviderClient(this)
        fused.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
            .addOnSuccessListener { loc ->
                if (loc != null && loc.accuracy > 0f && loc.accuracy <= 200f) {
                    commitCapturedWorkLocation(loc.latitude, loc.longitude)
                } else {
                    fused.getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, null)
                        .addOnSuccessListener { fallbackLoc ->
                            if (fallbackLoc != null && fallbackLoc.accuracy > 0f && fallbackLoc.accuracy <= 250f) {
                                commitCapturedWorkLocation(fallbackLoc.latitude, fallbackLoc.longitude)
                            } else {
                                Toast.makeText(
                                    this,
                                    "GPS signal weak indoors. Use 'Set Lat / Lng' or step near a gate.",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                }
            }
    }

    private fun commitCapturedWorkLocation(lat: Double, lng: Double) {
        val cfg = store.getConfig()
        GeofenceHelper.registerDutyGeofence(
            this, lat, lng, cfg.radiusMeters, cfg.dwellMinutes,
            persistNewWorkLocation = true
        ) { registered ->
            if (registered) {
                store.saveLastRadarCheck(0f, true)
                ActiveDwellVerificationWorker.scheduleAfterEnter(this, cfg.dwellMinutes)
                requestBatteryOptimizationWhitelistIfNeeded()
                refreshAll()
                Toast.makeText(
                    this,
                    "Work location & Dual-Geofence locked! Zero-Fail Guardian V8.4 active.",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                store.saveDutyLocation(lat, lng, cfg.radiusMeters)
                store.saveLastRadarCheck(0f, true)
                refreshAll()
                Toast.makeText(
                    this,
                    "Location saved! Ensure phone Location is ON for background geofencing.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /**
     * Fix 2A: Restored Manual Lat/Lng Coordinates Dialog.
     */
    private fun showManualLocationDialog() {
        val cfg = store.getConfig()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(14), dp(22), dp(8))
        }
        val etLat = EditText(this).apply {
            hint = "Company Latitude (e.g. 21.39743)"
            if (cfg.isSet) setText(cfg.lat.toString())
        }
        val etLng = EditText(this).apply {
            hint = "Company Longitude (e.g. 72.93959)"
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
                if (lat == null || lng == null || !lat.isFinite() || !lng.isFinite() ||
                    lat !in -90.0..90.0 || lng !in -180.0..180.0) {
                    Toast.makeText(this, "Valid Latitude (-90..90) aur Longitude (-180..180) daalein", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                store.saveDutyLocation(lat, lng, cfg.radiusMeters)
                ensurePermissionsAndRun {
                    GeofenceHelper.registerDutyGeofence(
                        this, lat, lng, cfg.radiusMeters, cfg.dwellMinutes,
                        persistNewWorkLocation = true
                    ) {
                        probeLiveDistanceRadar()
                        refreshAll()
                    }
                }
                refreshAll()
                Toast.makeText(this, "Company Duty Coordinates Locked!", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("🏠 Company Room Mode") { _, _ ->
                showCompanyRoomResidentDialog()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Fix 2B: Restored Anti-False Hajri Dwell Time, Radius & Weekly Off Day Configuration Dialog.
     */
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
            text = "Company Core Geofence Radius:"
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(12), 0, 0)
        }
        val radOptions = listOf(100f, 150f, 200f, 300f, 500f)
        val spRad = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                radOptions.map { "${it.toInt()} Meters (+85% Indoor Buffer)" }
            )
            setSelection(radOptions.indexOf(cfg.radiusMeters).coerceAtLeast(1))
        }

        val tvOff = TextView(this).apply {
            text = "Weekly Off Day (No Auto-Absent):"
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(12), 0, 0)
        }
        val days = listOf("No Week-Off (7-Day Mill)", "Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday")
        val dayConsts = listOf(
            0, Calendar.SUNDAY, Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY,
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
        val guardianHealth = GuardianEngine.health(this)
        val (activeShift, dutyDate) = store.resolveShiftAndDutyDate()

        // Always open as compact floating 3-row pop-up card by default (never auto-expand full screen!)
        val showDev = if (BuildConfig.IS_MASTER_APP) (manualDeveloperToggle ?: false) else false
        applyDeveloperVisibility(showDev)
        if (BuildConfig.IS_MASTER_APP) {
            bindMasterInstallStats(InstallTelemetryManager.getCachedStats(this))
        }

        val btnBatteryShield = findViewById<MaterialButton>(R.id.btnBatteryShield)
        btnBatteryShield.visibility = if (guardianHealth.batteryUnrestricted) View.GONE else View.VISIBLE

        val healthText = when (guardianHealth.state) {
            "MONITORING_READY" -> "Guardian V8.4 · Dual-Fence + Doze Alarms Ready"
            "PERMISSION_REQUIRED" -> "Guardian V8.4 · Background location permission required"
            "LOCATION_DISABLED" -> "Guardian V8.4 · Phone location is disabled"
            "BATTERY_OPTIMIZED" -> "Guardian V8.4 · Tap 'Enable Doze Shield' below for 24x7 reliability"
            "GEOFENCE_NOT_CONFIRMED" -> "Guardian V8.4 · Geofence registration needs attention"
            "GUARDIAN_DELAYED" -> "Guardian V8.4 · Background work delayed by Android"
            "CLOCK_REVIEW_REQUIRED" -> "Guardian V8.4 · Device clock changed · attendance dates need review"
            else -> "Guardian V8.4 · Zero-Fail Multi-Signal Engine Active"
        }
        val guardianHealthView = findViewById<TextView>(R.id.tvGuardianHealth)
        if (OemBatteryHelper.isAggressiveOem() && !OemBatteryHelper.isIgnoringBatteryOptimizations(this)) {
            guardianHealthView.setOnClickListener {
                runCatching { startActivity(OemBatteryHelper.buildBatteryWhitelistIntent(this)) }
                Toast.makeText(this, OemBatteryHelper.oemAutostartHint(), Toast.LENGTH_LONG).show()
            }
        }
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

        val gpsOn = isDeviceLocationEnabled()
        val tvGuardBadge = findViewById<TextView>(R.id.tvAutoGuardBadge)
        val ota = pendingOtaInfo
        when {
            ota != null && !BuildConfig.IS_MASTER_APP -> {
                tvGuardBadge.text = "⬇ UPDATE v${ota.versionName}"
                tvGuardBadge.setBackgroundResource(R.drawable.bg_pill_indigo)
                tvGuardBadge.setTextColor(Color.parseColor("#3730A3"))
            }
            !gpsOn -> {
                tvGuardBadge.text = "⚠ GPS OFF"
                tvGuardBadge.setBackgroundResource(R.drawable.bg_pill_rose)
                tvGuardBadge.setTextColor(Color.parseColor("#9F1239"))
            }
            !hasPerms -> {
                tvGuardBadge.text = "⚠ ALLOW GPS"
                tvGuardBadge.setBackgroundResource(R.drawable.bg_pill_rose)
                tvGuardBadge.setTextColor(Color.parseColor("#9F1239"))
            }
            !cfg.isSet -> {
                tvGuardBadge.text = "📍 SET COMPANY"
                tvGuardBadge.setBackgroundResource(R.drawable.bg_pill_amber)
                tvGuardBadge.setTextColor(Color.parseColor("#92400E"))
            }
            !guardianHealth.batteryUnrestricted -> {
                tvGuardBadge.text = "⚡ BATTERY"
                tvGuardBadge.setBackgroundResource(R.drawable.bg_pill_amber)
                tvGuardBadge.setTextColor(Color.parseColor("#92400E"))
            }
            else -> {
                if (BuildConfig.IS_MASTER_APP) {
                    tvGuardBadge.text = "👑 MASTER"
                    tvGuardBadge.setBackgroundResource(R.drawable.bg_pill_indigo)
                    tvGuardBadge.setTextColor(Color.parseColor("#3730A3"))
                } else {
                    tvGuardBadge.text = "● AUTO"
                    tvGuardBadge.setBackgroundResource(R.drawable.bg_pill_emerald)
                    tvGuardBadge.setTextColor(Color.parseColor("#047857"))
                }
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
            tvRadarStrip.text = "Zero-Fail V8.4 Engine · Indoor GPS + Shift Boundary Alarms"
            tvZoneBadge.text = "V8.4 RADAR"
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
            "WORKING" -> {
                tvStatus.text = "Working… (12H Shift in Progress)"
                tvStatus.setTextColor(Color.parseColor("#0284C7"))
                tvDetail.text = rec.note
                tvBadge.text = "WORKING ⏳"
                tvBadge.setBackgroundResource(R.drawable.bg_pill_amber)
                tvBadge.setTextColor(Color.parseColor("#92400E"))
            }
            "WORKING_DOUBLE" -> {
                tvStatus.text = "Working Double Duty… (P + ⏳)"
                tvStatus.setTextColor(Color.parseColor("#D97706"))
                tvDetail.text = rec.note
                tvBadge.text = "P + WORKING ⏳"
                tvBadge.setBackgroundResource(R.drawable.bg_pill_indigo)
                tvBadge.setTextColor(Color.parseColor("#3730A3"))
            }
            "DOUBLE" -> {
                tvStatus.text = "Double Hajri Verified (PP)"
                tvStatus.setTextColor(Color.parseColor("#4F46E5"))
                tvDetail.text = "Day (08–20) + Night (20–08) continuous double duty auto-recorded!"
                tvBadge.text = "DOUBLE PP"
                tvBadge.setBackgroundResource(R.drawable.bg_pill_indigo)
                tvBadge.setTextColor(Color.parseColor("#3730A3"))
            }
            "SHIFT_CHANGE" -> {
                tvStatus.text = "Shift Change Verified (P⇄)"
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
            "Work location is not set. Tap 'Lock Current GPS' or 'Set Lat / Lng' below."
        }

        val dayNames = mapOf(
            0 to "None (7-Day)", Calendar.SUNDAY to "Sunday", Calendar.MONDAY to "Monday",
            Calendar.TUESDAY to "Tuesday", Calendar.WEDNESDAY to "Wednesday",
            Calendar.THURSDAY to "Thursday", Calendar.FRIDAY to "Friday",
            Calendar.SATURDAY to "Saturday"
        )
        findViewById<TextView>(R.id.tvRuleSummary).text =
            "Dwell: ${cfg.dwellMinutes}m + Active Timer · <35m Short-Visit Reversal: ON · Rollover Alarms: 08:02/20:02 · Off: ${dayNames[cfg.weekOffDay] ?: "None (7-Day)"}"

        renderCalendar()
        masterDashboard?.syncInMemoryWorkersAndRender()
    }

    /**
     * Zero-Overlap 2-Layer Calendar Grid Renderer:
     * Each date cell is a dedicated vertical LinearLayout with:
     *  - Top TextView: Single-line Date Number (1..31) with includeFontPadding=false
     *  - Bottom TextView: Single-line Status Mark ("✓", "2x", "⇄", "✕", "WO", "·") with includeFontPadding=false
     * This guarantees date numbers and status ticks NEVER collide or wrap onto a 3rd overlapping line.
     */
    private fun renderCalendar() {
        val cfg = store.getConfig()
        val cal = Calendar.getInstance().apply {
            clear()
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
        val localProf = FirebaseSyncManager.get(this).getLocalProfile()
        val devDrawerOpen = findViewById<View>(R.id.devOptionsContainer).visibility == View.VISIBLE
        val cardView = physicalCardView ?: PhysicalHajriCardView(this).also {
            it.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                if (devDrawerOpen) LinearLayout.LayoutParams.WRAP_CONTENT else LinearLayout.LayoutParams.MATCH_PARENT
            )
            it.onSecretTitleFiveTap = { toggleDeveloperDrawer() }
            it.onOutsideCardTapped = {
                if (!BuildConfig.IS_MASTER_APP || !masterExecutiveModeActive) {
                    findViewById<View>(R.id.backdropOverlay).animate().alpha(0f).setDuration(170L).start()
                    it.animate().alpha(0f).scaleX(0.95f).scaleY(0.95f).setDuration(170L).withEndAction {
                        finish()
                        overridePendingTransition(0, 0)
                    }.start()
                }
            }
            it.onSelectedDateSecondTap = { dateStr ->
                val curToday = store.todayStr()
                if (dateStr <= curToday) {
                    val isToday = (dateStr == curToday)
                    MachineSelfieManager.showSelfieProofWindow(
                        this,
                        dateStr,
                        allowCapture = isToday
                    ) { slot ->
                        if (isToday) launchMachineSelfieCapture(dateStr, slot)
                    }
                }
            }
            it.onMonthHeaderTap = { showCardMonthPickerDialog() }
            it.onBackCoverDoubleTap = {
                MachineSelfieManager.showEditHisabDialog(this, viewYear, viewMonth) {
                    renderCalendar()
                }
            }
            it.onBackCoverLongPress = {
                val bmp = it.renderExportSheetBitmap()
                if (bmp != null) {
                    val mCal = Calendar.getInstance().apply { set(viewYear, viewMonth, 1) }
                    val mLabel = SimpleDateFormat("MMMM yyyy", Locale.US).format(mCal.time)
                    MachineSelfieManager.shareCardBitmapToWhatsApp(this, bmp, mLabel)
                }
            }
            physicalCardView = it
        }
        if (cardView.parent != grid) {
            (cardView.parent as? android.view.ViewGroup)?.removeView(cardView)
            grid.removeAllViews()
            grid.addView(cardView)
            var pView: android.view.ViewParent? = grid
            while (pView is android.view.ViewGroup) {
                pView.clipChildren = false
                pView.clipToPadding = false
                pView = pView.parent
            }
        }
        val todayStr = store.todayStr()
        fun buildPageData(y: Int, m: Int): PhysicalHajriCardView.CardPageData {
            return PhysicalHajriCardView.CardPageData(
                companyName = localProf.companyName.ifBlank { "Auto Hajri Mill" },
                workerName = localProf.name.ifBlank { "Worker" },
                workerSubtitle = localProf.role.ifBlank { "12H Auto Shift" },
                year = y,
                monthZeroBased = m,
                recordsMap = store.getMonthRecords(y, m),
                todayStr = todayStr,
                selectedDateStr = selectedDateStr,
                weekOffDay = cfg.weekOffDay,
                hideDatesMode = flipHideDatesMode,
                revealedDateStr = revealedFlipDateStr,
                dailyRate = MachineSelfieManager.getMonthHisab(this, y, m).dailyRate,
                upadAmount = MachineSelfieManager.getMonthHisab(this, y, m).upadAmount,
                expensesAmount = MachineSelfieManager.getMonthHisab(this, y, m).expensesAmount,
                activeLoomDates = MachineSelfieManager.getActiveLoomDatesForMonth(this, y, m, store),
                pendingSelfieDates = MachineSelfieManager.getPendingSelfieDatesForMonth(this, y, m, store)
            )
        }
        cardView.bind(
            data = buildPageData(viewYear, viewMonth),
            pageProvider = { py, pm -> buildPageData(py, pm) },
            onDateClick = { dateStr ->
                if (flipHideDatesMode) {
                    revealedFlipDateStr = if (revealedFlipDateStr == dateStr) null else dateStr
                }
                selectedDateStr = dateStr
                val rec = store.getRecord(dateStr)
                val parts = dateStr.split("-").mapNotNull { it.toIntOrNull() }
                val isWo = if (parts.size == 3 && cfg.weekOffDay > 0) {
                    Calendar.getInstance().apply { set(parts[0], parts[1] - 1, parts[2]) }.get(Calendar.DAY_OF_WEEK) == cfg.weekOffDay
                } else false
                updateSelectedDateLog(dateStr, rec, isWo)
                renderCalendar()
            },
            onMonthFlip = { delta ->
                val c = Calendar.getInstance().apply {
                    clear()
                    set(viewYear, viewMonth, 1)
                    add(Calendar.MONTH, delta)
                }
                viewYear = c.get(Calendar.YEAR)
                viewMonth = c.get(Calendar.MONTH)
                renderCalendar()
            }
        )
        val selParts = selectedDateStr.split("-").mapNotNull { it.toIntOrNull() }
        val selWo = if (selParts.size == 3 && cfg.weekOffDay > 0) {
            Calendar.getInstance().apply { set(selParts[0], selParts[1] - 1, selParts[2]) }.get(Calendar.DAY_OF_WEEK) == cfg.weekOffDay
        } else false
        updateSelectedDateLog(selectedDateStr, store.getRecord(selectedDateStr), selWo)
    }

    private fun updateSelectedDateLog(dateStr: String, rec: HajriRecord?, isWeekOff: Boolean) {
        val tv = findViewById<TextView>(R.id.tvSelectedDateLog)
        val cfg = store.getConfig()
        val hasPerms = GeofenceHelper.hasRequiredLocationPermissions(this)
        val gpsOn = isDeviceLocationEnabled()

        if (!gpsOn) {
            tv.setBackgroundColor(Color.parseColor("#FFE4E6"))
            tv.setTextColor(Color.parseColor("#9F1239"))
            tv.text = "⚠ Phone ka GPS band hai! Auto Hajri ke liye yahan 1 baar tap karke GPS chalu karein."
            tv.setOnClickListener { promptEnableDeviceGpsSwitch() }
            return
        }
        if (!hasPerms) {
            tv.setBackgroundColor(Color.parseColor("#FFE4E6"))
            tv.setTextColor(Color.parseColor("#9F1239"))
            tv.text = "⚠ Location permission 'Allow all the time' chahiye — Yahan tap karke allow karein."
            tv.setOnClickListener { ensurePermissionsAndRun { refreshAll() } }
            return
        }
        if (!cfg.isSet) {
            tv.setBackgroundColor(Color.parseColor("#FEF3C7"))
            tv.setTextColor(Color.parseColor("#92400E"))
            tv.text = "📍 Company location set nahi hai! Company ke andar aakar yahan tap karein."
            tv.setOnClickListener { ensurePermissionsAndRun { captureAndSaveDutySpot() } }
            return
        }

        tv.setBackgroundColor(Color.parseColor("#F8FAFC"))
        tv.setTextColor(Color.parseColor("#334155"))
        tv.setOnClickListener(null)

        val isTodaySelected = (dateStr == store.resolveShiftAndDutyDate().second)
        if (isTodaySelected && AppHealthManager.isBatterySaverOn(this)) {
            tv.setBackgroundColor(Color.parseColor("#FEF3C7"))
            tv.setTextColor(Color.parseColor("#92400E"))
            tv.text = "🔋 Battery Saver ON hai — background Hajri ruk sakti hai! Fix karne ke liye yahan tap karein."
            tv.setOnClickListener { AppHealthManager.showManagerSheet(this, store) { refreshAll() } }
            return
        }
        if (rec == null) {
            val liveDwell = if (isTodaySelected) store.getLiveDwellStatusText() else null
            if (liveDwell != null) {
                tv.setBackgroundColor(Color.parseColor("#ECFDF5"))
                tv.setTextColor(Color.parseColor("#065F46"))
                tv.text = "$dateStr  •  $liveDwell"
            } else {
                val suffix = if (isWeekOff) "Weekly Off Day (Chutti)" else "Auto Hajri Chalu Hai — Duty par aate hi hajri lagegi"
                tv.text = "$dateStr  •  $suffix"
            }
        } else {
            val dayPart = when {
                rec.dayMarked -> "Day (08–20): ✓ ${rec.dayTime}"
                rec.status == "WORKING" && rec.dayTime.isNotBlank() -> "Day (08–20): ⏳ Working (${rec.dayTime} ➔ 07:20 PM)"
                else -> "Day (08–20): —"
            }
            val nightPart = when {
                rec.nightMarked -> "Night (20–08): ✓ ${rec.nightTime}"
                (rec.status == "WORKING" || rec.status == "WORKING_DOUBLE") && rec.nightTime.isNotBlank() -> "Night (20–08): ⏳ Working (${rec.nightTime} ➔ 07:20 AM)"
                else -> "Night (20–08): —"
            }
            val units = "${rec.hajriUnits()} Hajri"
            tv.text = "$dateStr  •  ${rec.note} [$units]\n$dayPart   |   $nightPart"
        }
    }

    companion object {
        private val SHARED_BG_EXECUTOR = java.util.concurrent.Executors.newSingleThreadExecutor()
    }
}
