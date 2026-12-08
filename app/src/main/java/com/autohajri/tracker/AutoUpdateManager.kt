package com.autohajri.tracker

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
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
 * V12.0 100% Google Play Protect Clean Update Checker:
 * - Only reads the tiny 200-byte version.json manifest.
 * - Never requests unknown-app install permission or runs background APK installers.
 * - Opens the verified GitHub Release URL directly in the user's browser on tap.
 */
object AutoUpdateManager {

    private const val PREFS_NAME = "auto_hajri_ota_updater"
    private const val RELEASE_VERSION_URL =
        "https://github.com/mythakraj-eng/Auto-Hajri-tracker/releases/download/latest-apk/version.json"
    private const val API_RAW_VERSION_URL =
        "https://raw.githubusercontent.com/mythakraj-eng/Auto-Hajri-tracker/main/version.json"

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun standardHttpAgent(): String {
        return System.getProperty("http.agent")?.takeIf { it.isNotBlank() }
            ?: "Mozilla/5.0 (Linux; Android 14)"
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
                appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putInt("latest_remote_code", info.versionCode)
                    .putString("latest_remote_name", info.versionName)
                    .apply()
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
                    val notes = json.optString("releaseNotes", "New verified attendance update available.")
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
        val roleTitle = if (BuildConfig.IS_MASTER_APP) "Master App" else "Auto Hajri"
        AlertDialog.Builder(activity)
            .setTitle("⬇ $roleTitle Update (v${info.versionName})")
            .setMessage(
                "Naya update available hai (v${BuildConfig.VERSION_NAME} ➔ v${info.versionName}).\n\n" +
                    "• ${info.releaseNotes}\n" +
                    "• Aapki purani hajri aur backup 100% safe rahegi."
            )
            .setCancelable(true)
            .setPositiveButton("Download in Browser") { _, _ ->
                startUserInitiatedUpdate(activity, info)
            }
            .setNegativeButton("Later", null)
            .show()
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
