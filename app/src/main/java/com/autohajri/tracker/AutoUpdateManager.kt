package com.autohajri.tracker

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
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
 * GitHub Release Over-The-Air (OTA) Auto-Update Engine:
 * - Every time you push from Pydroid 3, versionCode increments automatically in version.json & build.gradle.kts.
 * - All Worker apps (and Master app) detect remoteVersionCode > BuildConfig.VERSION_CODE,
 *   download the right APK (Worker vs Master), and launch Android's package installer automatically.
 */
object AutoUpdateManager {

    private const val PREFS_NAME = "auto_hajri_ota_updater"
    private const val RELEASE_VERSION_URL =
        "https://github.com/mythakraj-eng/Auto-Hajri-tracker/releases/download/latest-apk/version.json"
    private const val API_RAW_VERSION_URL =
        "https://raw.githubusercontent.com/mythakraj-eng/Auto-Hajri-tracker/main/version.json"

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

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

    /**
     * Background check called by GuardianWorker so workers receive a notification even when app is closed.
     */
    fun checkAndNotifyInBackground(context: Context) {
        val appCtx = context.applicationContext
        runCatching {
            val info = fetchRemoteVersionInfo() ?: return
            if (info.versionCode > BuildConfig.VERSION_CODE) {
                val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val lastNotified = prefs.getInt("last_notified_version_code", 0)
                if (info.versionCode > lastNotified) {
                    prefs.edit().putInt("last_notified_version_code", info.versionCode).apply()
                    NotificationHelper.show(
                        appCtx,
                        "Auto Hajri Update v${info.versionName} Ready",
                        "Tap to open Auto Hajri and install the latest automatic update.",
                        1009
                    )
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
                    setRequestProperty("User-Agent", "AutoHajriPro-OTA-V8.6")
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
                    val force = json.optBoolean("forceUpdate", true)
                    val notes = json.optString("releaseNotes", "New automatic attendance update available.")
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
        val builder = AlertDialog.Builder(activity)
            .setTitle("⬇ $roleTitle Update (v${info.versionName})")
            .setMessage(
                "Naya automatic update available hai (v${BuildConfig.VERSION_NAME} ➔ v${info.versionName}).\n\n" +
                    "• ${info.releaseNotes}\n" +
                    "• Aapki purani hajri aur GPS setting 100% safe rahegi."
            )
            .setCancelable(!info.forceUpdate)
            .setPositiveButton("Update Now") { _, _ ->
                startDownloadAndInstall(activity, info)
            }
        if (!info.forceUpdate) {
            builder.setNegativeButton("Later", null)
        }
        builder.show()
    }

    fun startDownloadAndInstall(activity: Activity, info: OtaVersionInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!activity.packageManager.canRequestPackageInstalls()) {
                Toast.makeText(
                    activity,
                    "Allow 'Install unknown apps' once for automatic updates, then tap Update again.",
                    Toast.LENGTH_LONG
                ).show()
                runCatching {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")
                    )
                    activity.startActivity(intent)
                }
                return
            }
        }

        val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(18), dp(22), dp(14))
        }
        val tvProgress = TextView(activity).apply {
            text = "Downloading v${info.versionName} APK… 0%"
            textSize = 13f
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            progress = 0
            setPadding(0, dp(10), 0, 0)
        }
        layout.addView(tvProgress)
        layout.addView(progressBar)

        val progressDialog = AlertDialog.Builder(activity)
            .setTitle("Updating Auto Hajri…")
            .setView(layout)
            .setCancelable(false)
            .create()
        progressDialog.show()

        executor.execute {
            var conn: HttpURLConnection? = null
            try {
                val outDir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: activity.filesDir
                if (!outDir.exists()) outDir.mkdirs()
                val apkFile = File(outDir, if (BuildConfig.IS_MASTER_APP) "AutoHajriPro_Master_OTA.apk" else "AutoHajriPro_Worker_OTA.apk")
                if (apkFile.exists()) apkFile.delete()

                conn = (URL(info.apkUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = 15000
                    readTimeout = 30000
                    setRequestProperty("User-Agent", "AutoHajriPro-OTA-V8.6")
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code while downloading update")
                }
                val totalBytes = conn.contentLength.coerceAtLeast(1)
                var downloadedBytes = 0

                BufferedInputStream(conn.inputStream).use { input ->
                    FileOutputStream(apkFile).use { output ->
                        val buffer = ByteArray(8192)
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            output.write(buffer, 0, read)
                            downloadedBytes += read
                            val pct = ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            mainHandler.post {
                                progressBar.progress = pct
                                tvProgress.text = "Downloading v${info.versionName} APK… $pct%"
                            }
                        }
                        output.flush()
                    }
                }

                mainHandler.post {
                    runCatching { progressDialog.dismiss() }
                    launchPackageInstaller(activity, apkFile)
                }
            } catch (e: Exception) {
                mainHandler.post {
                    runCatching { progressDialog.dismiss() }
                    Toast.makeText(
                        activity,
                        "Direct download retry via browser (${e.message})",
                        Toast.LENGTH_LONG
                    ).show()
                    runCatching {
                        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.apkUrl)))
                    }
                }
            } finally {
                runCatching { conn?.disconnect() }
            }
        }
    }

    private fun launchPackageInstaller(activity: Activity, apkFile: File) {
        try {
            val apkUri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                FileProvider.getUriForFile(
                    activity,
                    "${activity.packageName}.fileprovider",
                    apkFile
                )
            } else {
                Uri.fromFile(apkFile)
            }
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(installIntent)
        } catch (e: Exception) {
            Toast.makeText(activity, "Installer error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
