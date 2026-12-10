package com.autohajri.tracker

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/**
 * V11.11 On-Device App Health & Anomaly Manager:
 * Continuously audits Auto Hajri Pro (permissions, GPS, Battery Saver, Battery Optimization,
 * automatic clock integrity, and workplace GPS setup) and guides workers with 1-tap fixes.
 * 100% Play Protect clean — uses standard Android settings intents only.
 */
object AppHealthManager {

    data class HealthAnomaly(
        val code: String,
        val severity: String, // "CRITICAL" or "WARNING"
        val title: String,
        val detail: String,
        val fixLabel: String
    )

    data class AppHealthReport(
        val permFineLoc: Boolean,
        val permBgLoc: Boolean,
        val gpsOn: Boolean,
        val batteryUnrestricted: Boolean,
        val batterySaverOn: Boolean,
        val clockOk: Boolean,
        val workplaceConfigured: Boolean,
        val notifAllowed: Boolean,
        val anomalies: List<HealthAnomaly>
    ) {
        val isHealthy: Boolean get() = anomalies.isEmpty()
        val hasCritical: Boolean get() = anomalies.any { it.severity == "CRITICAL" }
        val issueCount: Int get() = anomalies.size

        fun shortSummary(): String {
            if (anomalies.isEmpty()) return "Healthy"
            return anomalies.take(2).joinToString(" · ") { it.title }
        }

        fun pillLabel(): String {
            val first = anomalies.firstOrNull() ?: return ""
            return when {
                anomalies.size == 1 -> "⚠ ${first.title} · Fix →"
                else -> "⚠ ${anomalies.size} App Issues Found · Fix Now →"
            }
        }
    }

    fun extractTenDigitIndianMobile(raw: String): String? {
        val digits = raw.filter { it.isDigit() }
        val ten = when {
            digits.length == 10 -> digits
            digits.length == 11 && digits.startsWith("0") -> digits.substring(1)
            digits.length == 12 && digits.startsWith("91") -> digits.substring(2)
            else -> return null
        }
        return if (ten.length == 10 && ten[0] in '6'..'9') ten else null
    }

    fun normalizeIndianMobile(raw: String): String? {
        val ten = extractTenDigitIndianMobile(raw) ?: return null
        return "+91$ten"
    }

    fun isValidIndianMobile(raw: String): Boolean = extractTenDigitIndianMobile(raw) != null

    fun isBatterySaverOn(context: Context): Boolean {
        return runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isPowerSaveMode == true
        }.getOrDefault(false)
    }

    fun isGpsEnabled(context: Context): Boolean {
        return runCatching {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            lm?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true ||
                lm?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true
        }.getOrDefault(true)
    }

    fun inspect(context: Context, store: AttendanceStore = AttendanceStore(context)): AppHealthReport {
        val pHealth = PermissionCoachDialog.inspectHealth(context)
        val gpsOn = isGpsEnabled(context)
        val batterySaver = isBatterySaverOn(context)
        val clockOk = runCatching { GuardianEngine.clockIntegrityOk(context) }.getOrDefault(true)
        val workplaceSet = store.getConfig().isSet

        val issues = mutableListOf<HealthAnomaly>()

        if (!pHealth.fineLocation) {
            issues.add(
                HealthAnomaly(
                    code = "PERM_FINE",
                    severity = "CRITICAL",
                    title = "Location Permission Band",
                    detail = "Factory ke andar aane par automatic Hajri lagane ke liye Location permission zaroori hai.",
                    fixLabel = "Allow Location"
                )
            )
        }
        if (pHealth.fineLocation && !pHealth.backgroundLocation) {
            issues.add(
                HealthAnomaly(
                    code = "PERM_BG",
                    severity = "CRITICAL",
                    title = "Allow All The Time Missing",
                    detail = "Phone jeb mein hone par Hajri nahi lagegi jab tak 'Allow all the time' select na ho.",
                    fixLabel = "Set All The Time"
                )
            )
        }
        if (!gpsOn) {
            issues.add(
                HealthAnomaly(
                    code = "GPS_OFF",
                    severity = "CRITICAL",
                    title = "Phone GPS Band Hai",
                    detail = "Location / GPS switch OFF hai. Iske bina Auto Hajri aapki duty detect nahi kar sakti.",
                    fixLabel = "Turn ON GPS"
                )
            )
        }
        if (batterySaver) {
            issues.add(
                HealthAnomaly(
                    code = "BATTERY_SAVER",
                    severity = "CRITICAL",
                    title = "Battery Saver ON Hai",
                    detail = "Battery Saver background GPS aur Hajri check ko rok deta hai. Duty ke time isey OFF rakhein.",
                    fixLabel = "Turn OFF Saver"
                )
            )
        }
        if (!pHealth.batteryUnrestricted) {
            issues.add(
                HealthAnomaly(
                    code = "BATTERY_OPT",
                    severity = "WARNING",
                    title = "Battery Restricted Hai",
                    detail = "Android app ko background mein band kar sakta hai. Battery ko 'Unrestricted' par set karein.",
                    fixLabel = "Set Unrestricted"
                )
            )
        }
        if (!clockOk) {
            issues.add(
                HealthAnomaly(
                    code = "CLOCK_TAMPER",
                    severity = "WARNING",
                    title = "Phone Date/Time Galat Hai",
                    detail = "Manual time ki wajah se shift window galat ho sakti hai. 'Automatic date & time' ON karein.",
                    fixLabel = "Fix Date & Time"
                )
            )
        }
        if (!workplaceSet) {
            issues.add(
                HealthAnomaly(
                    code = "NO_WORKPLACE",
                    severity = "WARNING",
                    title = "Company GPS Set Nahi Hai",
                    detail = "Company ke andar khade hokar 1 baar GPS Lock karein taaki Auto Hajri shuru ho sake.",
                    fixLabel = "Auto-Detect GPS"
                )
            )
        }
        val localPhone = runCatching { FirebaseSyncManager.get(context).getLocalProfile().phone }.getOrDefault("")
        if (!isValidIndianMobile(localPhone)) {
            issues.add(
                HealthAnomaly(
                    code = "PHONE_INVALID",
                    severity = "WARNING",
                    title = "Mobile Number Galat / Missing",
                    detail = "Exact 10-digit Indian mobile number daalein taaki attendance backup aur alerts mil sakein.",
                    fixLabel = "Enter Number"
                )
            )
        }

        val notifOk = NotificationHelper.isNotificationsAllowed(context)
        if (!notifOk) {
            issues.add(
                HealthAnomaly(
                    code = "NOTIF_BLOCKED",
                    severity = "WARNING",
                    title = "Notifications Band Hain",
                    detail = "Master ke reminders aur update alerts ke liye Auto Hajri ki Notifications ON karein.",
                    fixLabel = "Allow Notif"
                )
            )
        }

        return AppHealthReport(
            permFineLoc = pHealth.fineLocation,
            permBgLoc = pHealth.backgroundLocation,
            gpsOn = gpsOn,
            batteryUnrestricted = pHealth.batteryUnrestricted,
            batterySaverOn = batterySaver,
            clockOk = clockOk,
            workplaceConfigured = workplaceSet,
            notifAllowed = notifOk,
            anomalies = issues
        )
    }

    fun showManagerSheet(
        activity: Activity,
        store: AttendanceStore,
        onRequestRefresh: () -> Unit = {}
    ) {
        val report = inspect(activity, store)
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        fun pillBg(fillHex: String, radiusDp: Int, strokeHex: String? = null, strokeDp: Int = 1): GradientDrawable {
            return GradientDrawable().apply {
                setColor(Color.parseColor(fillHex))
                cornerRadius = dp(radiusDp).toFloat()
                if (strokeHex != null) setStroke(dp(strokeDp), Color.parseColor(strokeHex))
            }
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(22))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadii = floatArrayOf(
                    dp(24).toFloat(), dp(24).toFloat(),
                    dp(24).toFloat(), dp(24).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
        }

        // Top drag handle
        root.addView(android.view.View(activity).apply {
            background = pillBg("#CBD5E1", 4)
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, 0, 0, dp(14))
            }
        })

        // Header
        val hdrRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val hdrCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        hdrCol.addView(TextView(activity).apply {
            text = if (report.isHealthy) "App Health Manager · All Good" else "App Health Manager · ${report.issueCount} Issue${if (report.issueCount > 1) "s" else ""}"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17f)
            setTypeface(null, Typeface.BOLD)
        })
        hdrCol.addView(TextView(activity).apply {
            text = if (report.isHealthy) {
                "Sabhi permissions, GPS aur battery settings bilkul sahi hain."
            } else {
                "Niche di gayi problem fix karte hi Auto Hajri 100% smooth chalegi."
            }
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setPadding(0, dp(3), 0, 0)
        })
        hdrRow.addView(hdrCol)
        root.addView(hdrRow)

        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(14), 0, dp(12)) }
        }
        val listCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        var dialogRef: AlertDialog? = null

        if (report.isHealthy) {
            val okCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(16), dp(16), dp(16))
                background = pillBg("#ECFDF5", 16, "#10B981", 1)
            }
            okCard.addView(TextView(activity).apply {
                text = "✓ Zero Anomalies Detected"
                setTextColor(Color.parseColor("#047857"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
                setTypeface(null, Typeface.BOLD)
            })
            okCard.addView(TextView(activity).apply {
                text = "• Location: Allow all the time ✓\n• GPS Switch: ON ✓\n• Battery Saver: OFF ✓\n• Battery Mode: Unrestricted ✓\n• Clock & Company GPS: Ready ✓"
                setTextColor(Color.parseColor("#065F46"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                setPadding(0, dp(6), 0, 0)
            })
            listCol.addView(okCard)
        } else {
            for (issue in report.anomalies) {
                val isCrit = issue.severity == "CRITICAL"
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    background = pillBg(
                        if (isCrit) "#FFF1F2" else "#FFFBEB",
                        14,
                        if (isCrit) "#FDA4AF" else "#FCD34D",
                        1
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(0, 0, 0, dp(10)) }
                }
                val topRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                topRow.addView(TextView(activity).apply {
                    text = if (isCrit) "🔴 ${issue.title}" else "🟡 ${issue.title}"
                    setTextColor(Color.parseColor(if (isCrit) "#9F1239" else "#92400E"))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
                    setTypeface(null, Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                val fixBtn = TextView(activity).apply {
                    text = issue.fixLabel
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
                    setTypeface(null, Typeface.BOLD)
                    setPadding(dp(12), dp(7), dp(12), dp(7))
                    background = pillBg(if (isCrit) "#E11D48" else "#D97706", 10)
                    setOnClickListener {
                        dialogRef?.dismiss()
                        executeFixAction(activity, issue.code, onRequestRefresh)
                    }
                }
                topRow.addView(fixBtn)
                card.addView(topRow)

                card.addView(TextView(activity).apply {
                    text = issue.detail
                    setTextColor(Color.parseColor("#334155"))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                    setPadding(0, dp(6), 0, 0)
                })
                listCol.addView(card)
            }
        }

        scroll.addView(listCol)
        root.addView(scroll)

        // Bottom actions
        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnSync = TextView(activity).apply {
            text = "🔄 Re-Check & Sync Now"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = pillBg("#059669", 12)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, dp(8), 0)
            }
            setOnClickListener {
                AutoHajriForegroundService.syncLiveNotification(activity)
                ActiveDwellVerificationWorker.triggerImmediateCheck(activity)
                FirebaseSyncManager.get(activity).syncAllLocalRecords()
                Toast.makeText(activity, "Live GPS, Notification & Cloud Sync triggered!", Toast.LENGTH_SHORT).show()
                dialogRef?.dismiss()
                onRequestRefresh()
            }
        }
        val btnClose = TextView(activity).apply {
            text = "Close"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = pillBg("#F1F5F9", 12)
            setOnClickListener { dialogRef?.dismiss() }
        }
        btnRow.addView(btnSync)
        btnRow.addView(btnClose)
        root.addView(btnRow)

        val dlg = AlertDialog.Builder(activity)
            .setView(root)
            .create()
        dialogRef = dlg
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.show()
        dlg.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun executeFixAction(activity: Activity, code: String, onRequestRefresh: () -> Unit) {
        when (code) {
            "PERM_FINE", "PERM_BG", "BATTERY_OPT" -> {
                PermissionCoachDialog.showNextStepIfNeeded(activity, forceShow = true)
            }
            "GPS_OFF" -> {
                runCatching {
                    activity.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                }
            }
            "BATTERY_SAVER" -> {
                val opened = runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                        activity.startActivity(Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS))
                        true
                    } else false
                }.getOrDefault(false)
                if (!opened) {
                    runCatching { activity.startActivity(Intent(Settings.ACTION_SETTINGS)) }
                }
            }
            "CLOCK_TAMPER" -> {
                runCatching { activity.startActivity(Intent(Settings.ACTION_DATE_SETTINGS)) }
            }
            "NO_WORKPLACE" -> {
                ActiveDwellVerificationWorker.triggerImmediateCheck(activity)
                Toast.makeText(activity, "Company GPS auto-detect chalu kar diya hai — 10 second wait karein.", Toast.LENGTH_SHORT).show()
                onRequestRefresh()
            }
            "PHONE_INVALID" -> {
                if (activity is AppCompatActivity) {
                    SmartOnboardingDialog.showSmartProfileOnboardingIfNeeded(activity, AttendanceStore(activity), forceEdit = true) {
                        onRequestRefresh()
                    }
                }
            }
            "NOTIF_BLOCKED" -> {
                val opened = runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                            putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
                        }
                        activity.startActivity(intent)
                        true
                    } else false
                }.getOrDefault(false)
                if (!opened) {
                    runCatching { activity.startActivity(Intent(Settings.ACTION_SETTINGS)) }
                }
            }
        }
    }
}
