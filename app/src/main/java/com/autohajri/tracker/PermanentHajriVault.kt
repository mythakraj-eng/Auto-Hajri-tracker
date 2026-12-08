package com.autohajri.tracker

import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Uninstall-Proof Permanent Hajri Backup Vault:
 * - Saves all attendance records + locked company GPS + room guard settings into
 *   Phone Storage -> Documents/AutoHajriVault/hajri_vault_<id>.json via MediaStore (zero extra permissions).
 * - Files in Documents/ persist even if the worker completely uninstalls the app.
 * - On fresh install/reinstall, restores all previous Hajri & GPS settings automatically before rendering.
 */
object PermanentHajriVault {

    private const val VAULT_SUBDIR = "AutoHajriVault"
    private const val PREFS_RESTORE_FLAG = "v9_vault_restored_once"
    private val ioExecutor = Executors.newSingleThreadExecutor()

    @SuppressLint("HardwareIds")
    fun deviceIdShort(context: Context): String {
        val raw = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()
        val clean = raw.filter { it.isLetterOrDigit() }.take(12)
        return if (clean.isNotEmpty()) clean else "worker"
    }

    private fun vaultFileName(context: Context): String =
        "hajri_vault_${deviceIdShort(context)}.json"

    fun backupAsync(context: Context) {
        val appCtx = context.applicationContext
        ioExecutor.execute {
            runCatching { backupNow(appCtx) }
        }
    }

    @Synchronized
    fun backupNow(context: Context) {
        val appCtx = context.applicationContext
        val db = LocalAttendanceDatabase(appCtx)
        val records = try {
            db.getAllRecords()
        } finally {
            db.close()
        }
        val prefs = appCtx.getSharedPreferences("auto_hajri_pro_prefs", Context.MODE_PRIVATE)
        val dutySet = prefs.getBoolean("duty_set", false)

        // Never overwrite an existing non-empty vault with an empty fresh install
        if (records.isEmpty() && !dutySet) return

        val root = JSONObject().apply {
            put("schema", 9)
            put("updatedAt", System.currentTimeMillis())
            put("duty_set", dutySet)
            put("duty_lat", prefs.getString("duty_lat", "0.0") ?: "0.0")
            put("duty_lng", prefs.getString("duty_lng", "0.0") ?: "0.0")
            put("duty_radius", prefs.getFloat("duty_radius", 150f).toDouble())
            put("dwell_minutes", prefs.getInt("dwell_minutes", 15))
            put("week_off", prefs.getInt("week_off", java.util.Calendar.SUNDAY))
            put("duty_set_epoch", prefs.getLong("duty_set_epoch", 0L))

            val roomCfg = CompanyRoomGuard.getConfig(appCtx)
            put("room_mode", roomCfg.mode)
            put("room_has_pin", roomCfg.hasRoomPin)
            put("room_lat", roomCfg.roomLat.toString())
            put("room_lng", roomCfg.roomLng.toString())
            put("room_radius", roomCfg.roomRadiusMeters.toDouble())

            val arr = JSONArray()
            for (r in records) {
                arr.put(JSONObject().apply {
                    put("date", r.date)
                    put("dayMarked", r.dayMarked)
                    put("dayTime", r.dayTime)
                    put("nightMarked", r.nightMarked)
                    put("nightTime", r.nightTime)
                    put("status", r.status)
                    put("note", r.note)
                })
            }
            put("records", arr)
        }

        writeVaultJson(appCtx, root.toString())
    }

    @Synchronized
    fun restoreIfNeeded(context: Context): Int {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences("auto_hajri_pro_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean(PREFS_RESTORE_FLAG, false)) return 0

        val db = LocalAttendanceDatabase(appCtx)
        val existingCount = try {
            db.getAllRecords().size
        } finally {
            db.close()
        }

        // Only auto-restore if local DB is empty (fresh install / reinstall)
        if (existingCount > 0 && prefs.getBoolean("duty_set", false)) {
            prefs.edit().putBoolean(PREFS_RESTORE_FLAG, true).apply()
            return 0
        }

        val rawJson = readVaultJson(appCtx)
        if (rawJson.isNullOrBlank()) {
            return 0
        }

        return try {
            val root = JSONObject(rawJson)
            val editor = prefs.edit()
            if (!prefs.getBoolean("duty_set", false) && root.optBoolean("duty_set", false)) {
                editor.putBoolean("duty_set", true)
                    .putString("duty_lat", root.optString("duty_lat", "0.0"))
                    .putString("duty_lng", root.optString("duty_lng", "0.0"))
                    .putFloat("duty_radius", root.optDouble("duty_radius", 150.0).toFloat())
                    .putInt("dwell_minutes", root.optInt("dwell_minutes", 15))
                    .putInt("week_off", root.optInt("week_off", java.util.Calendar.SUNDAY))
                    .putLong("duty_set_epoch", root.optLong("duty_set_epoch", System.currentTimeMillis()))
            }
            editor.putBoolean(PREFS_RESTORE_FLAG, true).commit()

            val roomMode = root.optString("room_mode", "")
            if (roomMode.isNotEmpty()) {
                CompanyRoomGuard.setResidentMode(appCtx, roomMode)
            }
            if (root.optBoolean("room_has_pin", false)) {
                val rLat = root.optString("room_lat", "0.0").toDoubleOrNull() ?: 0.0
                val rLng = root.optString("room_lng", "0.0").toDoubleOrNull() ?: 0.0
                val rRad = root.optDouble("room_radius", 28.0).toFloat()
                if (rLat != 0.0 && rLng != 0.0) {
                    CompanyRoomGuard.saveRoomExclusionSpot(appCtx, rLat, rLng, rRad)
                }
            }

            val arr = root.optJSONArray("records") ?: JSONArray()
            var restored = 0
            val restoreDb = LocalAttendanceDatabase(appCtx)
            try {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val date = o.optString("date", "")
                    if (date.isBlank()) continue
                    if (restoreDb.get(date) == null) {
                        restoreDb.save(
                            HajriRecord(
                                date = date,
                                dayMarked = o.optBoolean("dayMarked", false),
                                dayTime = o.optString("dayTime", ""),
                                nightMarked = o.optBoolean("nightMarked", false),
                                nightTime = o.optString("nightTime", ""),
                                status = o.optString("status", "PRESENT"),
                                note = o.optString("note", "")
                            )
                        )
                        restored++
                    }
                }
            } finally {
                restoreDb.close()
            }
            restored
        } catch (_: Exception) {
            0
        }
    }

    private fun writeVaultJson(context: Context, jsonText: String) {
        val fileName = vaultFileName(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val collection = MediaStore.Files.getContentUri("external")
            val existingUri = findMediaStoreVaultUri(context, fileName)
            val targetUri: Uri? = if (existingUri != null) {
                existingUri
            } else {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOCUMENTS + "/" + VAULT_SUBDIR
                    )
                }
                resolver.insert(collection, values)
            }
            if (targetUri != null) {
                resolver.openOutputStream(targetUri, "wt")?.use { out ->
                    out.write(jsonText.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            }
        } else {
            val dir = File(
                context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir,
                VAULT_SUBDIR
            )
            if (!dir.exists()) dir.mkdirs()
            File(dir, fileName).writeText(jsonText, Charsets.UTF_8)
        }
    }

    private fun readVaultJson(context: Context): String? {
        val fileName = vaultFileName(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val uri = findMediaStoreVaultUri(context, fileName) ?: return null
            return runCatching {
                context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
                    it.readText()
                }
            }.getOrNull()
        } else {
            val dir = File(
                context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir,
                VAULT_SUBDIR
            )
            val file = File(dir, fileName)
            return if (file.exists()) runCatching { file.readText(Charsets.UTF_8) }.getOrNull() else null
        }
    }

    private fun findMediaStoreVaultUri(context: Context, fileName: String): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val collection = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ?"
        val args = arrayOf(fileName)
        return runCatching {
            context.contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    ContentUris.withAppendedId(collection, id)
                } else null
            }
        }.getOrNull()
    }
}
