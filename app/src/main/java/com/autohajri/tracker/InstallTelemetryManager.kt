package com.autohajri.tracker

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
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
 * V9.0 Fixed Worker Install & Daily Active Telemetry:
 * - Master App (IS_MASTER_APP == true) ONLY reads stats and NEVER increments worker_unique_installs or active_today!
 * - Uses persistent ANDROID_ID so uninstalling/reinstalling on the same phone doesn't create fake duplicate counts.
 * - Enforces activeToday <= workerUniqueInstalls so Active Today can never exceed Installed Worker Phones.
 */
object InstallTelemetryManager {

    private const val PREFS_NAME = "auto_hajri_install_telemetry_v90"
    private const val NAMESPACE = "mythakraj_autohajri_pro_v90"
    private const val GITHUB_RELEASES_API = "https://api.github.com/repos/mythakraj-eng/Auto-Hajri-tracker/releases"
    const val WORKER_APK_DIRECT_URL = "https://github.com/mythakraj-eng/Auto-Hajri-tracker/releases/download/latest-apk/AutoHajriPro_Worker.apk"

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    @SuppressLint("HardwareIds")
    fun getOrCreateInstallId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        var id = prefs.getString("install_uuid", null)
        if (id.isNullOrBlank()) {
            val androidId = runCatching {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            }.getOrNull().orEmpty()
            id = if (androidId.isNotBlank()) "aid_$androidId" else UUID.randomUUID().toString()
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
     * ONLY Worker APKs register into worker_unique_installs & active_<today>.
     */
    fun reportInstallAndDailyActiveIfNeeded(context: Context) {
        if (BuildConfig.IS_MASTER_APP) return // Master app NEVER inflates Worker install or active counts!
        val appCtx = context.applicationContext
        val deviceKey = getOrCreateInstallId(appCtx)
        executor.execute {
            runCatching {
                val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

                // 1. One-time unique worker install registration (deduplicated per deviceKey via cloud key check)
                if (!prefs.getBoolean("install_ping_recorded", false)) {
                    val alreadyRegistered = fetchCloudKey("dev_$deviceKey")
                    if (alreadyRegistered > 0) {
                        prefs.edit().putBoolean("install_ping_recorded", true).apply()
                    } else {
                        incrementCloudKey("dev_$deviceKey")
                        val workerCount = incrementCloudKey("worker_unique_installs")
                        if (workerCount > 0) {
                            prefs.edit()
                                .putBoolean("install_ping_recorded", true)
                                .putInt("cached_worker_installs", workerCount)
                                .apply()
                        }
                    }
                }

                // 2. Daily active worker phone heartbeat (deduplicated per deviceKey + date)
                val todayKey = SimpleDateFormat("yyyy_MM_dd", Locale.US).format(Date())
                if (prefs.getString("last_active_day_ping", "") != todayKey) {
                    val seenToday = fetchCloudKey("seen_${todayKey}_$deviceKey")
                    if (seenToday > 0) {
                        prefs.edit().putString("last_active_day_ping", todayKey).apply()
                    } else {
                        incrementCloudKey("seen_${todayKey}_$deviceKey")
                        val activeCount = incrementCloudKey("worker_active_$todayKey")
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
    }

    fun getCachedStats(context: Context): MasterInstallStats {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val workerInstalls = prefs.getInt("cached_worker_installs", 0)
        val activeToday = prefs.getInt("cached_active_today", 0).coerceAtMost(workerInstalls)
        val ghTotal = prefs.getInt("cached_gh_total_downloads", 0)
        val ghWorker = prefs.getInt("cached_gh_worker_downloads", 0)
        val lastSync = prefs.getString("cached_last_sync_time", "Tap Refresh") ?: "Tap Refresh"
        return MasterInstallStats(
            workerUniqueInstalls = workerInstalls,
            totalUniqueInstalls = workerInstalls + 1,
            activeToday = activeToday,
            githubTotalDownloads = ghTotal,
            githubWorkerDownloads = ghWorker,
            lastSyncedTime = lastSync,
            isLive = false
        )
    }

    fun fetchMasterInstallStats(context: Context, onResult: (MasterInstallStats) -> Unit) {
        val appCtx = context.applicationContext
        executor.execute {
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val todayKey = SimpleDateFormat("yyyy_MM_dd", Locale.US).format(Date())

            val (fbWorkers, fbActive) = fetchFirebaseWorkerCounts()
            val workerRemote = if (fbWorkers > 0) fbWorkers else fetchCloudKey("worker_unique_installs")
            val activeRemote = if (fbActive >= 0 && fbWorkers > 0) fbActive else fetchCloudKey("worker_active_$todayKey")
            val (ghTotal, ghWorker) = fetchGitHubReleaseDownloads()

            val workerFinal = if (workerRemote >= 0) workerRemote else prefs.getInt("cached_worker_installs", 0)
            val rawActive = if (activeRemote >= 0) activeRemote else prefs.getInt("cached_active_today", 0)
            // Guarantee Active Today NEVER exceeds Total Worker Phones Installed
            val activeFinal = rawActive.coerceIn(0, workerFinal)
            val ghTotalFinal = if (ghTotal >= 0) ghTotal else prefs.getInt("cached_gh_total_downloads", 0)
            val ghWorkerFinal = if (ghWorker >= 0) ghWorker else prefs.getInt("cached_gh_worker_downloads", 0)
            val nowStr = SimpleDateFormat("hh:mm:ss a", Locale.US).format(Date())

            prefs.edit()
                .putInt("cached_worker_installs", workerFinal)
                .putInt("cached_active_today", activeFinal)
                .putInt("cached_gh_total_downloads", ghTotalFinal)
                .putInt("cached_gh_worker_downloads", ghWorkerFinal)
                .putString("cached_last_sync_time", nowStr)
                .apply()

            val stats = MasterInstallStats(
                workerUniqueInstalls = workerFinal,
                totalUniqueInstalls = workerFinal + 1,
                activeToday = activeFinal,
                githubTotalDownloads = ghTotalFinal,
                githubWorkerDownloads = ghWorkerFinal,
                lastSyncedTime = nowStr,
                isLive = (workerRemote >= 0 || ghTotal >= 0)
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
                setRequestProperty("User-Agent", "AutoHajriPro-V9.0")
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

    private fun fetchFirebaseWorkerCounts(): Pair<Int, Int> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("https://auto-hajri-default-rtdb.firebaseio.com/workers.json").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode !in 200..299) return Pair(-1, -1)
            val body = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
            if (body.isBlank() || body == "null") return Pair(0, 0)
            val root = JSONObject(body)
            val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            var workers = 0
            var activeToday = 0
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val node = root.optJSONObject(k) ?: continue
                val prof = node.optJSONObject("profile") ?: continue
                if (prof.optBoolean("isMaster", false) && root.length() > 1) continue
                workers++
                if (prof.optString("lastActiveDate", "") == todayStr) {
                    activeToday++
                }
            }
            Pair(workers, activeToday)
        } catch (_: Exception) {
            Pair(-1, -1)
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
                setRequestProperty("User-Agent", "AutoHajriPro-Master-V9.0")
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
