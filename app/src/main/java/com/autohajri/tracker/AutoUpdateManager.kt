package com.autohajri.tracker

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

data class OtaVersionInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val forceUpdate: Boolean,
    val releaseNotes: String
)

/**
 * V11.13 100% Google Play Protect Clean Update Checker + Kore Hindi Voice-Guided Sheet:
 * - Zero REQUEST_INSTALL_PACKAGES, zero background APK downloading.
 * - Opens a sleek Material-3 Bottom Sheet with studio Kore Hindi voice instructions
 *   and hands off cleanly to Chrome for trusted download & update.
 */
object AutoUpdateManager {

    private const val PREFS_NAME = "auto_hajri_ota_updater"
    private const val RELEASE_VERSION_URL =
        "https://github.com/mythakraj-eng/Auto-Hajri-tracker/releases/download/latest-apk/version.json"
    private const val API_RAW_VERSION_URL =
        "https://raw.githubusercontent.com/mythakraj-eng/Auto-Hajri-tracker/main/version.json"

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activePlayer: MediaPlayer? = null
    private var voiceMuted: Boolean = false

    private fun standardHttpAgent(): String {
        return System.getProperty("http.agent")?.takeIf { it.isNotBlank() }
            ?: "Mozilla/5.0 (Linux; Android 14)"
    }

    private fun stopVoice() {
        runCatching {
            activePlayer?.stop()
            activePlayer?.release()
        }
        activePlayer = null
    }

    private fun playVoice(context: Context, rawResId: Int) {
        if (voiceMuted) return
        stopVoice()
        runCatching {
            val appCtx = context.applicationContext
            val mp = MediaPlayer()
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            mp.setAudioAttributes(attrs)
            val afd = appCtx.resources.openRawResourceFd(rawResId) ?: return@runCatching
            mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            afd.close()
            mp.setVolume(1.0f, 1.0f)
            mp.setOnCompletionListener {
                runCatching { it.release() }
                if (activePlayer === it) activePlayer = null
            }
            mp.setOnErrorListener { player, _, _ ->
                runCatching { player.release() }
                if (activePlayer === player) activePlayer = null
                true
            }
            mp.prepare()
            activePlayer = mp
            mp.start()
        }
    }

    fun schedulePeriodicOtaCheck(context: Context) {
        runCatching {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<OtaVoiceCheckWorker>(6, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                "autohajri_ota_voice_check",
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }
    }

    fun checkForUpdate(
        context: Context,
        onUpdateAvailable: (OtaVersionInfo) -> Unit,
        onNoUpdate: (() -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        executor.execute {
            val info = fetchRemoteVersionInfo()
            if (info != null && info.versionCode > BuildConfig.VERSION_CODE) {
                val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val lastNotified = prefs.getInt("last_notified_version_code", 0)
                prefs.edit()
                    .putInt("latest_remote_code", info.versionCode)
                    .putString("latest_remote_name", info.versionName)
                    .apply()
                if (lastNotified < info.versionCode) {
                    prefs.edit().putInt("last_notified_version_code", info.versionCode).apply()
                    NotificationHelper.showUpdateReadyNotification(appCtx, info.versionName)
                }
                mainHandler.post { onUpdateAvailable(info) }
            } else {
                mainHandler.post { onNoUpdate?.invoke() }
            }
        }
    }

    fun checkAndNotifyInBackground(context: Context) {
        val appCtx = context.applicationContext
        runCatching {
            val info = fetchRemoteVersionInfo() ?: return
            if (info.versionCode > BuildConfig.VERSION_CODE) {
                val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val lastNotifiedCode = prefs.getInt("last_notified_version_code", 0)
                prefs.edit()
                    .putInt("latest_remote_code", info.versionCode)
                    .putString("latest_remote_name", info.versionName)
                    .apply()
                if (lastNotifiedCode < info.versionCode) {
                    prefs.edit().putInt("last_notified_version_code", info.versionCode).apply()
                    NotificationHelper.showUpdateReadyNotification(appCtx, info.versionName)
                }
            }
        }
    }

    private fun fetchRemoteVersionInfo(): OtaVersionInfo? {
        val urls = listOf(RELEASE_VERSION_URL, API_RAW_VERSION_URL)
        for (u in urls) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL("$u?t=${System.currentTimeMillis()}").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = 7000
                    readTimeout = 7000
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("Cache-Control", "no-cache")
                    setRequestProperty("User-Agent", standardHttpAgent())
                }
                if (conn.responseCode in 200..299) {
                    val body = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                    val json = JSONObject(body)
                    val code = json.optInt("versionCode", 0)
                    val name = json.optString("versionName", "")
                    val workerUrl = json.optString(
                        "workerApkUrl",
                        "https://github.com/mythakraj-eng/Auto-Hajri-tracker/releases/download/latest-apk/AutoHajriPro_Worker.apk"
                    )
                    val masterUrl = json.optString(
                        "masterApkUrl",
                        "https://github.com/mythakraj-eng/Auto-Hajri-tracker/releases/download/latest-apk/AutoHajriPro_Master.apk"
                    )
                    val force = json.optBoolean("forceUpdate", false)
                    val notes = json.optString(
                        "changelog",
                        json.optString("releaseNotes", "New verified attendance update available.")
                    )
                    if (code > 0) {
                        val targetUrl = if (BuildConfig.IS_MASTER_APP) masterUrl else workerUrl
                        return OtaVersionInfo(code, name, targetUrl, force, notes)
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { conn?.disconnect() }
            }
        }
        return null
    }

    fun showUpdateDialog(activity: Activity, info: OtaVersionInfo) {
        if (activity.isFinishing || activity.isDestroyed) return
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        fun pillBg(fillHex: String, radiusDp: Int, strokeHex: String? = null, strokeDp: Int = 1): GradientDrawable {
            return GradientDrawable().apply {
                setColor(Color.parseColor(fillHex))
                cornerRadius = dp(radiusDp).toFloat()
                if (strokeHex != null) setStroke(dp(strokeDp), Color.parseColor(strokeHex))
            }
        }

        val roleTitle = if (BuildConfig.IS_MASTER_APP) "Auto Hajri Master" else "Auto Hajri"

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

        // Drag handle
        root.addView(View(activity).apply {
            background = pillBg("#CBD5E1", 4)
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, 0, 0, dp(14))
            }
        })

        // Top Row: Version Badge + Kore Hindi Voice Toggle
        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(TextView(activity).apply {
            text = "NEW UPDATE · v${info.versionName}"
            setTextColor(Color.parseColor("#047857"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = pillBg("#ECFDF5", 10, "#10B981", 1)
        })
        topRow.addView(View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        val voiceBtn = TextView(activity).apply {
            text = if (voiceMuted) "🔇 Muted" else "🔊 Hindi Voice"
            setTextColor(Color.parseColor(if (voiceMuted) "#64748B" else "#1E1B4B"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = pillBg(if (voiceMuted) "#F1F5F9" else "#EEF2FF", 10, "#CBD5E1", 1)
            setOnClickListener {
                voiceMuted = !voiceMuted
                text = if (voiceMuted) "🔇 Muted" else "🔊 Hindi Voice"
                setTextColor(Color.parseColor(if (voiceMuted) "#64748B" else "#1E1B4B"))
                background = pillBg(if (voiceMuted) "#F1F5F9" else "#EEF2FF", 10, "#CBD5E1", 1)
                if (voiceMuted) stopVoice() else playVoice(activity, R.raw.v1113_update_intro)
            }
        }
        topRow.addView(voiceBtn)
        root.addView(topRow)

        // Headline
        root.addView(TextView(activity).apply {
            text = "$roleTitle Update Available"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(12), 0, dp(4))
        })
        root.addView(TextView(activity).apply {
            text = "v${BuildConfig.VERSION_NAME} ➔ v${info.versionName} • Purani Hajri 100% safe rahegi."
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
        })

        // Clean 2-Step Visual Guide Card
        val stepsCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = pillBg("#F8FAFC", 16, "#E2E8F0", 1)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(14), 0, dp(14)) }
        }
        stepsCard.addView(TextView(activity).apply {
            text = "Update Kaise Karein (Sirf 2 Tap):"
            setTextColor(Color.parseColor("#1E293B"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTypeface(null, Typeface.BOLD)
        })
        stepsCard.addView(TextView(activity).apply {
            text = "1. Neeche hare button 'Update Now' par tap karein (Chrome mein file download hogi).\n" +
                "2. Download pura hone par upar 'Open' par tap karein aur 'Update' daba dein."
            setTextColor(Color.parseColor("#334155"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setPadding(0, dp(6), 0, 0)
        })
        root.addView(stepsCard)

        var dialogRef: AlertDialog? = null

        // Primary Emerald CTA
        val btnUpdate = TextView(activity).apply {
            text = "⬇️ Update Auto Hajri Now"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = pillBg("#059669", 14)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                dialogRef?.dismiss()
                playVoice(activity, R.raw.v1113_update_chrome)
                startUserInitiatedUpdate(activity, info)
            }
        }
        root.addView(btnUpdate)

        if (!info.forceUpdate) {
            root.addView(TextView(activity).apply {
                text = "Baad mein karenge (Later)"
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#64748B"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(12), dp(12), dp(12), dp(4))
                setOnClickListener {
                    stopVoice()
                    dialogRef?.dismiss()
                }
            })
        }

        val dlg = AlertDialog.Builder(activity)
            .setView(root)
            .setCancelable(!info.forceUpdate)
            .create()
        dialogRef = dlg
        dlg.setOnDismissListener {
            // Keep chrome voice playing if user tapped Update, otherwise stop intro voice
        }
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.show()
        dlg.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        playVoice(activity, R.raw.v1113_update_intro)
    }

    fun startUserInitiatedUpdate(activity: Activity, info: OtaVersionInfo) {
        PermanentHajriVault.backupAsync(activity)
        FirebaseSyncManager.get(activity).syncAllLocalRecords()
        runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("${info.apkUrl}?v=${info.versionCode}")))
        }.onFailure { e ->
            Toast.makeText(activity, "Could not open browser: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}


class OtaVoiceCheckWorker(
    context: Context,
    params: WorkerParameters
) : Worker(context, params) {
    override fun doWork(): Result {
        AutoUpdateManager.checkAndNotifyInBackground(applicationContext)
        if (!BuildConfig.IS_MASTER_APP) {
            MachineSelfieManager.checkPendingMasterSelfieRequest(
                applicationContext,
                AttendanceStore(applicationContext),
                null
            )
        }
        return Result.success()
    }
}
