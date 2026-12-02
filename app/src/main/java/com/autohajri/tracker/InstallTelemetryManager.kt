package com.autohajri.tracker

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

data class MasterInstallStats(
    val workerUniqueInstalls: Int,
    val totalUniqueInstalls: Int,
    val activeToday: Int,
    val githubTotalDownloads: Int,
    val githubWorkerDownloads: Int,
    val lastSyncedTime: String,
    val isLive: Boolean
)

/**
 * Zero-Config Cloud Install & Active Device Telemetry:
 * - Every Worker APK (even shared via WhatsApp/Bluetooth) registers a 1-time anonymous install ping
 *   on first launch and a 1-per-day active heartbeat.
 * - Only the Master APK (BuildConfig.IS_MASTER_APP == true) can view the Master Analytics Console
 *   showing Total Worker Installs, Active Phones Today, and GitHub Release APK Downloads.
 */
object InstallTelemetryManager {

    private const val PREFS_NAME = "auto_hajri_install_telemetry_v85"
    private const val NAMESPACE = "mythakraj_autohajri_pro_v85"
    private const val GITHUB_RELEASES_API = "https://api.github.com/repos/mythakraj-eng/Auto-Hajri-tracker/releases"
    const val WORKER_APK_DIRECT_URL = "https://github.com/mythakraj-eng/Auto-Hajri-tracker/releases/download/latest-apk/AutoHajriPro_Worker.apk"

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun getOrCreateInstallId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        var id = prefs.getString("install_uuid", null)
        if (id.isNullOrBlank()) {
            id = UUID.randomUUID().toString()
            prefs.edit()
                .putString("install_uuid", id)
                .putString("device_model", "${Build.MANUFACTURER} ${Build.MODEL}")
                .putLong("first_install_ms", System.currentTimeMillis())
                .apply()
        }
        return id
    }

    /**
     * Called automatically in background from MainActivity and GuardianWorker.
     * Ensures each physical phone installation is counted once (and retries automatically if offline).
     */
    fun reportInstallAndDailyActiveIfNeeded(context: Context) {
        val appCtx = context.applicationContext
        getOrCreateInstallId(appCtx)
        executor.execute {
            runCatching {
                val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val isMaster = BuildConfig.IS_MASTER_APP

                // 1. One-time unique install registration per physical phone install
                if (!prefs.getBoolean("install_ping_recorded", false)) {
                    val totalCount = incrementCloudKey("total_unique_installs")
                    val roleKey = if (isMaster) "master_unique_installs" else "worker_unique_installs"
                    val roleCount = incrementCloudKey(roleKey)
                    if (totalCount > 0 || roleCount > 0) {
                        val editor = prefs.edit().putBoolean("install_ping_recorded", true)
                        if (totalCount > 0) editor.putInt("cached_total_installs", totalCount)
                        if (!isMaster && roleCount > 0) editor.putInt("cached_worker_installs", roleCount)
                        editor.apply()
                    }
                }

                // 2. Daily active phone heartbeat (counted at most once per calendar date per phone)
                val todayKey = SimpleDateFormat("yyyy_MM_dd", Locale.US).format(Date())
                if (prefs.getString("last_active_day_ping", "") != todayKey) {
                    val activeCount = incrementCloudKey("active_$todayKey")
                    if (activeCount > 0) {
                        prefs.edit()
                            .putString("last_active_day_ping", todayKey)
                            .putInt("cached_active_today", activeCount)
                            .apply()
                    }
                }
            }
        }
    }

    fun getCachedStats(context: Context): MasterInstallStats {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val workerInstalls = prefs.getInt("cached_worker_installs", 0)
        val totalInstalls = prefs.getInt("cached_total_installs", maxOf(1, workerInstalls))
        val activeToday = prefs.getInt("cached_active_today", 1)
        val ghTotal = prefs.getInt("cached_gh_total_downloads", 0)
        val ghWorker = prefs.getInt("cached_gh_worker_downloads", 0)
        val lastSync = prefs.getString("cached_last_sync_time", "Tap Refresh") ?: "Tap Refresh"
        return MasterInstallStats(
            workerUniqueInstalls = workerInstalls,
            totalUniqueInstalls = totalInstalls,
            activeToday = activeToday,
            githubTotalDownloads = ghTotal,
            githubWorkerDownloads = ghWorker,
            lastSyncedTime = lastSync,
            isLive = false
        )
    }

    /**
     * Master-only live telemetry fetch: queries cloud install counters + GitHub Releases API.
     */
    fun fetchMasterInstallStats(context: Context, onResult: (MasterInstallStats) -> Unit) {
        val appCtx = context.applicationContext
        executor.execute {
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val todayKey = SimpleDateFormat("yyyy_MM_dd", Locale.US).format(Date())

            val workerRemote = fetchCloudKey("worker_unique_installs")
            val totalRemote = fetchCloudKey("total_unique_installs")
            val activeRemote = fetchCloudKey("active_$todayKey")
            val (ghTotal, ghWorker) = fetchGitHubReleaseDownloads()

            val workerFinal = if (workerRemote >= 0) workerRemote else prefs.getInt("cached_worker_installs", 0)
            val totalFinal = if (totalRemote >= 0) maxOf(totalRemote, workerFinal) else maxOf(prefs.getInt("cached_total_installs", 1), workerFinal)
            val activeFinal = if (activeRemote >= 0) maxOf(1, activeRemote) else prefs.getInt("cached_active_today", 1)
            val ghTotalFinal = if (ghTotal >= 0) ghTotal else prefs.getInt("cached_gh_total_downloads", 0)
            val ghWorkerFinal = if (ghWorker >= 0) ghWorker else prefs.getInt("cached_gh_worker_downloads", 0)
            val nowStr = SimpleDateFormat("hh:mm:ss a", Locale.US).format(Date())

            prefs.edit()
                .putInt("cached_worker_installs", workerFinal)
                .putInt("cached_total_installs", totalFinal)
                .putInt("cached_active_today", activeFinal)
                .putInt("cached_gh_total_downloads", ghTotalFinal)
                .putInt("cached_gh_worker_downloads", ghWorkerFinal)
                .putString("cached_last_sync_time", nowStr)
                .apply()

            val stats = MasterInstallStats(
                workerUniqueInstalls = workerFinal,
                totalUniqueInstalls = totalFinal,
                activeToday = activeFinal,
                githubTotalDownloads = ghTotalFinal,
                githubWorkerDownloads = ghWorkerFinal,
                lastSyncedTime = nowStr,
                isLive = (workerRemote >= 0 || totalRemote >= 0 || ghTotal >= 0)
            )
            mainHandler.post { onResult(stats) }
        }
    }

    private fun incrementCloudKey(key: String): Int {
        val urls = listOf(
            "https://api.counterapi.dev/v1/$NAMESPACE/$key/up",
            "https://abacus.jasoncameron.dev/hit/$NAMESPACE/$key"
        )
        for (url in urls) {
            val count = requestJsonCount(url)
            if (count >= 0) return count
        }
        return -1
    }

    private fun fetchCloudKey(key: String): Int {
        val urls = listOf(
            "https://api.counterapi.dev/v1/$NAMESPACE/$key",
            "https://abacus.jasoncameron.dev/get/$NAMESPACE/$key"
        )
        for (url in urls) {
            val count = requestJsonCount(url, treat404AsZero = true)
            if (count >= 0) return count
        }
        return -1
    }

    private fun requestJsonCount(urlStr: String, treat404AsZero: Boolean = false): Int {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "AutoHajriPro-V8.5")
            }
            val code = conn.responseCode
            if (code in 200..299) {
                val body = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                val json = JSONObject(body)
                when {
                    json.has("count") -> json.optInt("count", 0)
                    json.has("value") -> json.optInt("value", 0)
                    else -> -1
                }
            } else if (treat404AsZero && (code == 400 || code == 404)) {
                0
            } else {
                -1
            }
        } catch (_: Exception) {
            -1
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun fetchGitHubReleaseDownloads(): Pair<Int, Int> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(GITHUB_RELEASES_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 7000
                readTimeout = 7000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "AutoHajriPro-Master-V8.5")
            }
            if (conn.responseCode !in 200..299) return Pair(-1, -1)
            val body = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
            val releases = JSONArray(body)
            var totalDownloads = 0
            var workerDownloads = 0
            for (i in 0 until releases.length()) {
                val rel = releases.optJSONObject(i) ?: continue
                val assets = rel.optJSONArray("assets") ?: continue
                for (j in 0 until assets.length()) {
                    val asset = assets.optJSONObject(j) ?: continue
                    val name = asset.optString("name", "")
                    val dl = asset.optInt("download_count", 0)
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        totalDownloads += dl
                        if (!name.contains("Master", ignoreCase = true)) {
                            workerDownloads += dl
                        }
                    }
                }
            }
            Pair(totalDownloads, workerDownloads)
        } catch (_: Exception) {
            Pair(-1, -1)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
