package com.autohajri.tracker

import android.app.Activity
import android.app.Dialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import java.util.Locale

/**
 * V11.35 Worker Card-Open Voice & Written Prompts:
 * 1. Missing Worker Name -> Compact Surat Pink floating dialog + Hindi TTS voice prompt on card open.
 * 2. GPS / Location / Background / Battery / Notification OFF -> Hindi TTS voice + compact written fix dialog
 *    + high-priority system notification with smart anti-spam cooldown.
 * Strictly Worker APK only (zero Master UI impact; never opens full-screen dev drawer).
 */
object WorkerVoicePromptManager {

    private const val PREFS_VOICE = "worker_voice_prompt_v1"
    private const val CHANNEL_HEALTH_VOICE = "autohajri_health_voice_alert"
    private const val NOTIF_ID_HEALTH_VOICE = 9411

    private const val HEALTH_DIALOG_COOLDOWN_MS = 10 * 60 * 1000L // 10 min between in-app popups
    private const val HEALTH_NOTIF_COOLDOWN_MS = 30 * 60 * 1000L  // 30 min between status-bar alerts

    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeech: String? = null
    private var activeDialog: Dialog? = null

    private val PLACEHOLDER_NAMES = setOf(
        "", "worker", "new worker", "unknown", "user", "auto hajri worker",
        "worker name", "guest", "test", "unnamed", "na", "n/a", "-"
    )

    fun isWorkerNameMissing(name: String?): Boolean {
        val clean = (name ?: "").trim().lowercase(Locale.US)
        return clean.length < 2 || clean in PLACEHOLDER_NAMES
    }

    fun speakHindi(context: Context, text: String) {
        if (text.isBlank()) return
        val appCtx = context.applicationContext
        if (tts != null && ttsReady) {
            runCatching {
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "ah_voice_${System.currentTimeMillis()}")
            }
            return
        }
        pendingSpeech = text
        if (tts == null) {
            runCatching {
                tts = TextToSpeech(appCtx) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        val hiLocale = Locale("hi", "IN")
                        val res = tts?.setLanguage(hiLocale)
                        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                            tts?.setLanguage(Locale.getDefault())
                        }
                        tts?.setSpeechRate(0.95f)
                        ttsReady = true
                        val queued = pendingSpeech
                        pendingSpeech = null
                        if (!queued.isNullOrBlank()) {
                            tts?.speak(queued, TextToSpeech.QUEUE_FLUSH, null, "ah_voice_${System.currentTimeMillis()}")
                        }
                    }
                }
            }
        }
    }

    fun stopSpeaking() {
        pendingSpeech = null
        runCatching { tts?.stop() }
    }

    /**
     * Entry point called when Worker opens the Hajri Card (onResume).
     * Priority 1: If worker name is missing -> show Voice + Written Name Prompt.
     * Priority 2: Otherwise check GPS & Permissions -> show Voice + Written Health Alert + Notification.
     */
    fun runCardOpenChecks(activity: Activity, store: AttendanceStore, onProfileOrHealthChanged: () -> Unit) {
        if (BuildConfig.IS_MASTER_APP || activity.isFinishing || activity.isDestroyed) return
        if (activeDialog?.isShowing == true) return

        val prof = FirebaseSyncManager.get(activity).getLocalProfile()
        if (isWorkerNameMissing(prof.name)) {
            mainHandler.postDelayed({
                if (!activity.isFinishing && !activity.isDestroyed && activeDialog?.isShowing != true) {
                    showMissingNameVoiceDialog(activity, store, onProfileOrHealthChanged)
                }
            }, 450L)
            return
        }

        mainHandler.postDelayed({
            if (!activity.isFinishing && !activity.isDestroyed && activeDialog?.isShowing != true) {
                checkAndPromptHealthVoiceIfNeeded(activity, store, onProfileOrHealthChanged)
            }
        }, 650L)
    }

    private fun showMissingNameVoiceDialog(
        activity: Activity,
        store: AttendanceStore,
        onSaved: () -> Unit
    ) {
        val prof = FirebaseSyncManager.get(activity).getLocalProfile()
        val voiceLine = "Namaste! Aapka naam abhi hajri card mein nahi dala hai. Kripya apna poora naam likh kar save karein."

        val d = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        fun pill(fill: String, radiusDp: Int = 12, stroke: String? = null): GradientDrawable {
            return GradientDrawable().apply {
                setColor(Color.parseColor(fill))
                cornerRadius = dp(radiusDp).toFloat()
                if (stroke != null) setStroke(dp(1), Color.parseColor(stroke))
            }
        }

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.setCanceledOnTouchOutside(true)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(16))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FDF2FC"))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(2), Color.parseColor("#B85BB4"))
            }
        }

        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(TextView(activity).apply {
            text = "🙏 Apna Naam Daalein"
            setTextColor(Color.parseColor("#18111E"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16.5f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        topRow.addView(TextView(activity).apply {
            text = "🔊 Sunein"
            setTextColor(Color.parseColor("#7E22CE"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = pill("#F3E8FF", 10, "#C084FC")
            setOnClickListener { speakHindi(activity, voiceLine) }
        })
        root.addView(topRow)

        root.addView(TextView(activity).apply {
            text = "Aapke Hajri Card par abhi naam nahi dala hai.\nKripya apna poora naam likhein taaki aapki hajri aur salary sahi naam se save ho sake."
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setPadding(0, dp(10), 0, dp(12))
        })

        val etName = EditText(activity).apply {
            hint = "Apna poora naam likhein (Jaise: Rajesh Kumar)"
            setTextColor(Color.parseColor("#0F172A"))
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setPadding(dp(12), dp(11), dp(12), dp(11))
            background = pill("#FFFFFF", 12, "#94A3B8")
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(etName)

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        btnRow.addView(TextView(activity).apply {
            text = "Baad Mein"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(11), dp(10), dp(11))
            background = pill("#E2E8F0", 11)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.36f)
            setOnClickListener {
                stopSpeaking()
                dialog.dismiss()
            }
        })
        btnRow.addView(TextView(activity).apply {
            text = "✅ Naam Save Karein"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(11), dp(10), dp(11))
            background = pill("#0B3D91", 11)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.64f).apply {
                leftMargin = dp(8)
            }
            setOnClickListener {
                val entered = etName.text.toString().trim()
                if (isWorkerNameMissing(entered)) {
                    Toast.makeText(activity, "Kripya kam se kam 2 akshar ka sahi naam likhein", Toast.LENGTH_SHORT).show()
                    speakHindi(activity, "Kripya apna sahi poora naam likhein.")
                    return@setOnClickListener
                }
                FirebaseSyncManager.get(activity).saveLocalProfile(
                    name = entered,
                    phone = prof.phone,
                    companyName = prof.companyName.ifBlank { "Saboo Silk Mills" },
                    role = prof.role.ifBlank { "Worker • Auto Shift" }
                )
                stopSpeaking()
                dialog.dismiss()
                Toast.makeText(activity, "✅ Naam save ho gaya: $entered", Toast.LENGTH_SHORT).show()
                onSaved()
                // After saving name, also check GPS/Permissions if anything is OFF
                mainHandler.postDelayed({
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        checkAndPromptHealthVoiceIfNeeded(activity, store, onSaved)
                    }
                }, 600L)
            }
        })
        root.addView(btnRow)

        dialog.setContentView(root)
        dialog.window?.setLayout((activity.resources.displayMetrics.widthPixels * 0.90f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.setOnDismissListener {
            stopSpeaking()
            if (activeDialog == dialog) activeDialog = null
        }
        activeDialog = dialog
        dialog.show()
        etName.requestFocus()
        speakHindi(activity, voiceLine)
    }

    /**
     * Checks GPS & all required permissions via AppHealthManager.
     * If anything is OFF: posts high-priority notification + plays Hindi Voice + shows compact fix dialog.
     */
    fun checkAndPromptHealthVoiceIfNeeded(
        activity: Activity,
        store: AttendanceStore,
        onFixed: () -> Unit,
        forceShow: Boolean = false
    ) {
        if (BuildConfig.IS_MASTER_APP || activity.isFinishing || activity.isDestroyed) return

        val health = runCatching { AppHealthManager.inspect(activity, store) }.getOrNull() ?: return
        val issues = mutableListOf<Pair<String, String>>() // (Label, Short Voice Phrase)

        if (!health.permFineLoc) {
            issues.add("1. 🔐 Location Permission BAND hai" to "location permission band hai")
        } else if (!health.permBgLoc) {
            issues.add("2. 🌐 Background Location ('Allow All The Time') BAND hai" to "background location 'Allow all the time' band hai")
        }
        if (!health.gpsOn) {
            issues.add("3. 📍 Phone ka GPS BAND hai" to "phone ka GPS band hai")
        }
        if (!health.batteryUnrestricted) {
            issues.add("4. 🔋 Battery Restricted hai (Unrestricted chahiye)" to "battery setting unrestricted nahi hai")
        }
        if (!health.notifAllowed) {
            issues.add("5. 🔔 Notification BAND hai" to "notification band hai")
        }

        val prefs = activity.getSharedPreferences(PREFS_VOICE, Context.MODE_PRIVATE)
        val nm = activity.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val profName = FirebaseSyncManager.get(activity).getLocalProfile().name.trim()
        val workerGreeting = if (!isWorkerNameMissing(profName)) "Namaste $profName ji!" else "Namaste!"

        if (issues.isEmpty()) {
            runCatching { nm?.cancel(NOTIF_ID_HEALTH_VOICE) }
            if (prefs.getBoolean("was_guided_fixing", false)) {
                prefs.edit().putBoolean("was_guided_fixing", false).putBoolean("pending_master_voice_fix", false).apply()
                speakHindi(activity, "Shabash! $workerGreeting Aapki Auto Hajri ab 100 percent chalu ho gayi hai.")
                Toast.makeText(activity, "✅ Auto Hajri 100% Healthy & Active!", Toast.LENGTH_LONG).show()
                onFixed()
            }
            return
        }

        val pendingMasterFix = prefs.getBoolean("pending_master_voice_fix", false)
        val now = System.currentTimeMillis()

        // V11.39 Step-by-Step Personalized Hindi Voice Instruction for the exact next missing setting
        val stepVoiceLine = when {
            !health.permFineLoc ->
                "$workerGreeting Aapki Auto Hajri ke liye location permission band hai. Neeche hare button par dabayein aur Allow chunein."
            !health.permBgLoc ->
                "$workerGreeting Bahut badhiya! Ab Allow all the time chunein taaki screen band hone par bhi aapki hajri lag sake."
            !health.gpsOn ->
                "$workerGreeting Aapke phone ka GPS band hai. Neeche hare button par dabakar Location chalu kar dein."
            !health.batteryUnrestricted ->
                "$workerGreeting Aakhiri kadam! Battery ko Unrestricted karein taaki Auto Hajri background mein band na ho."
            else ->
                "$workerGreeting Notification chalu karein taaki hajri aur update ki jaankari milti rahe."
        }
        val voiceLine = stepVoiceLine

        // 1. High-Priority System Notification (30-min cooldown, bypassed on Master trigger)
        val lastNotifMs = prefs.getLong("last_health_notif_ms", 0L)
        if (forceShow || pendingMasterFix || now - lastNotifMs >= HEALTH_NOTIF_COOLDOWN_MS) {
            postHealthAlertNotification(activity, issues.map { it.first })
            prefs.edit().putLong("last_health_notif_ms", now).apply()
        }

        // 2. Compact Floating Step-by-Step Voice + Written Dialog (bypassed on Master trigger)
        val lastDialogMs = prefs.getLong("last_health_dialog_ms", 0L)
        if (!forceShow && !pendingMasterFix && now - lastDialogMs < HEALTH_DIALOG_COOLDOWN_MS) return
        prefs.edit()
            .putLong("last_health_dialog_ms", now)
            .putBoolean("pending_master_voice_fix", false)
            .putBoolean("was_guided_fixing", true)
            .apply()

        val d = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        fun pill(fill: String, radiusDp: Int = 12, stroke: String? = null): GradientDrawable {
            return GradientDrawable().apply {
                setColor(Color.parseColor(fill))
                cornerRadius = dp(radiusDp).toFloat()
                if (stroke != null) setStroke(dp(1), Color.parseColor(stroke))
            }
        }

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.setCanceledOnTouchOutside(true)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FFF7ED"))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(2), Color.parseColor("#EA580C"))
            }
        }

        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(TextView(activity).apply {
            text = "⚠️ GPS / Permission Alert"
            setTextColor(Color.parseColor("#9A3412"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        topRow.addView(TextView(activity).apply {
            text = "🔊 Sunein"
            setTextColor(Color.parseColor("#C2410C"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(9), dp(5), dp(9), dp(5))
            background = pill("#FFEDD5", 10, "#FB923C")
            setOnClickListener { speakHindi(activity, voiceLine) }
        })
        root.addView(topRow)

        root.addView(TextView(activity).apply {
            text = "Sahi Auto Hajri ke liye neeche di gayi setting chalu karna zaroori hai:"
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setPadding(0, dp(8), 0, dp(8))
        })

        issues.forEach { (label, _) ->
            root.addView(TextView(activity).apply {
                text = "❌  $label"
                setTextColor(Color.parseColor("#991B1B"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(10), dp(7), dp(10), dp(7))
                background = pill("#FEF2F2", 10, "#FCA5A5")
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            })
        }

        val primaryLabel = when {
            !health.permFineLoc -> "1. 📍 लोकेशन चालू करें (Allow)"
            !health.permBgLoc -> "2. 🕒 हर समय लोकेशन (All Time)"
            !health.gpsOn -> "3. 📡 GPS चालू करें"
            !health.batteryUnrestricted -> "4. 🔋 बैटरी Unrestricted करें"
            else -> "5. 🔔 नोटिफिकेशन चालू करें"
        }

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        btnRow.addView(TextView(activity).apply {
            text = "Baad Mein"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), dp(10), dp(8), dp(10))
            background = pill("#E2E8F0", 10)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.34f)
            setOnClickListener {
                stopSpeaking()
                dialog.dismiss()
            }
        })
        btnRow.addView(TextView(activity).apply {
            text = primaryLabel
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), dp(10), dp(8), dp(10))
            background = pill("#EA580C", 10)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.66f).apply {
                leftMargin = dp(8)
            }
            setOnClickListener {
                stopSpeaking()
                dialog.dismiss()
                // Reset dialog cooldown so once they return from Settings we advance to the next step immediately
                prefs.edit().putLong("last_health_dialog_ms", 0L).putBoolean("was_guided_fixing", true).apply()
                when {
                    !health.permFineLoc || !health.permBgLoc -> {
                        AppHealthManager.showManagerSheet(activity, store) { onFixed() }
                    }
                    !health.gpsOn -> runCatching {
                        activity.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                    }
                    !health.batteryUnrestricted -> runCatching {
                        activity.startActivity(OemBatteryHelper.buildBatteryWhitelistIntent(activity))
                    }.onFailure {
                        AppHealthManager.showManagerSheet(activity, store) { onFixed() }
                    }
                    else -> runCatching {
                        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                            putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
                        }
                        activity.startActivity(intent)
                    }.onFailure {
                        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.parse("package:${activity.packageName}")
                        }
                        runCatching { activity.startActivity(fallback) }
                    }
                }
            }
        })
        root.addView(btnRow)

        dialog.setContentView(root)
        dialog.window?.setLayout((activity.resources.displayMetrics.widthPixels * 0.90f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.setOnDismissListener {
            stopSpeaking()
            if (activeDialog == dialog) activeDialog = null
        }
        activeDialog = dialog
        dialog.show()
        speakHindi(activity, voiceLine)
    }

    /**
     * V11.39: Called in background when Master taps "Send In-App Hindi Voice Fix" (zero WhatsApp).
     * Immediately posts high-priority Hindi notification, speaks Hindi voice guidance, and arms
     * the 1-button-at-a-time Hindi Wizard to pop up instantly when the worker opens the app.
     */
    fun triggerRemoteVoiceAlertFromBackground(context: Context, customWorkerName: String = "") {
        if (BuildConfig.IS_MASTER_APP) return
        val appCtx = context.applicationContext
        val store = AttendanceStore(appCtx)
        val health = runCatching { AppHealthManager.inspect(appCtx, store) }.getOrNull() ?: return

        val issues = mutableListOf<String>()
        val voiceParts = mutableListOf<String>()
        if (!health.permFineLoc) {
            issues.add("Location Permission BAND hai")
            voiceParts.add("location permission band hai")
        } else if (!health.permBgLoc) {
            issues.add("Allow All The Time BAND hai")
            voiceParts.add("background location band hai")
        }
        if (!health.gpsOn) {
            issues.add("Phone ka GPS BAND hai")
            voiceParts.add("phone ka GPS band hai")
        }
        if (!health.batteryUnrestricted) {
            issues.add("Battery Restricted hai")
            voiceParts.add("battery unrestricted nahi hai")
        }
        if (!health.notifAllowed) {
            issues.add("Notification BAND hai")
            voiceParts.add("notification band hai")
        }

        if (issues.isEmpty()) return

        val prefs = appCtx.getSharedPreferences(PREFS_VOICE, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean("pending_master_voice_fix", true)
            .putLong("last_health_dialog_ms", 0L)
            .putLong("last_health_notif_ms", System.currentTimeMillis())
            .apply()

        postHealthAlertNotification(appCtx, issues)

        val localName = customWorkerName.ifBlank {
            FirebaseSyncManager.get(appCtx).getLocalProfile().name.trim()
        }
        val greet = if (!isWorkerNameMissing(localName)) "Namaste $localName ji!" else "Namaste!"
        val speech = "$greet Aapki Auto Hajri ruki hui hai kyunki ${voiceParts.joinToString(", aur ")}. Kripya Auto Hajri app kholkar hare button par dabayein aur 10 second mein theek karein."
        mainHandler.post { speakHindi(appCtx, speech) }
    }

    private fun postHealthAlertNotification(context: Context, issueLabels: List<String>) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_HEALTH_VOICE,
                    "GPS & Permission Alerts",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Alerts worker when GPS or required permissions are turned off"
                }
                nm.createNotificationChannel(ch)
            }
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pi = PendingIntent.getActivity(
                context, 9412, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val body = issueLabels.joinToString(" • ")
            val notif = NotificationCompat.Builder(context, CHANNEL_HEALTH_VOICE)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("⚠️ Auto Hajri: GPS / Permission Band Hai")
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText("$body\nTap karke abhi chalu karein."))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(NOTIF_ID_HEALTH_VOICE, notif)
        }
    }
}
