package com.autohajri.tracker

import android.Manifest
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * V11.25 Two-Times Machine Selfie Proof, Anti-Fake GPS Stamp, Back-Cover Hisab, WhatsApp Export & Master Remote Audit:
 * - Slot 1: Shift IN (With Machine) -> schedules Shift-End Selfie 2 prompt automatically.
 * - Slot 2: Shift OUT (With Machine) -> locks Verified Present (P) in AttendanceStore.
 * - Burns crisp anti-fake stamp: Mill GPS Distance + LIVE CAMERA + exact timestamp.
 * - Syncs lightweight JPEG thumbnail + metadata to Firebase RTDB for Master live audit.
 */
object MachineSelfieManager {

    private const val PREF_NAME = "machine_selfie_proofs_v1"
    private const val PREF_HISAB = "hajri_card_hisab_v1"
    private const val RTDB_BASE = "https://auto-hajri-default-rtdb.firebaseio.com"
    private const val PREF_SELFIE_RULES = "machine_selfie_rules_v1"

    const val MODE_OPTIONAL = "OPTIONAL"
    const val MODE_PENDING_TAG = "PENDING_TAG"
    const val MODE_STRICT = "STRICT"

    const val POLICY_GLOBAL = "GLOBAL"
    const val POLICY_EXEMPT = "EXEMPT"
    const val POLICY_MANDATORY = "MANDATORY"

    data class WorkerSelfieOverride(
        val selfiePolicy: String = POLICY_GLOBAL,
        val forceWorkingDate: String = "",
        val forceStopDate: String = ""
    )

    data class SelfieRulesSnapshot(
        val globalMode: String = MODE_OPTIONAL,
        val overrides: Map<String, WorkerSelfieOverride> = emptyMap()
    )
    private val ioExec = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    data class SelfieEntry(
        val slot: Int,
        val dateStr: String,
        val timestampText: String,
        val distanceText: String,
        val capturedAtMs: Long,
        val localFile: File?
    )

    data class MonthHisab(
        val dailyRate: Int,
        val upadAmount: Int,
        val expensesAmount: Int
    )

    private fun selfieDir(context: Context): File {
        val dir = File(context.filesDir, "machine_selfies")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun prepareCaptureFile(context: Context, dateStr: String, slot: Int): Pair<File, Uri> {
        val rawFile = File(selfieDir(context), "${dateStr}_slot${slot}_raw.jpg")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", rawFile)
        return rawFile to uri
    }

    fun getSelfieEntry(context: Context, dateStr: String, slot: Int): SelfieEntry? {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString("${dateStr}_s$slot", null) ?: return null
        return runCatching {
            val j = JSONObject(raw)
            val file = File(selfieDir(context), "${dateStr}_slot$slot.jpg")
            SelfieEntry(
                slot = slot,
                dateStr = dateStr,
                timestampText = j.optString("tsText", ""),
                distanceText = j.optString("distText", "LIVE CAMERA"),
                capturedAtMs = j.optLong("tsMs", 0L),
                localFile = if (file.exists()) file else null
            )
        }.getOrNull()
    }

    fun countSelfiesForDate(context: Context, dateStr: String): Int {
        var c = 0
        if (getSelfieEntry(context, dateStr, 1) != null) c++
        if (getSelfieEntry(context, dateStr, 2) != null) c++
        return c
    }

    // ================= BACK COVER HISAB (Daily Rate / Upad / Expenses) =================
    fun getMonthHisab(context: Context, year: Int, monthZeroBased: Int): MonthHisab {
        val p = context.getSharedPreferences(PREF_HISAB, Context.MODE_PRIVATE)
        val key = String.format(Locale.US, "%04d_%02d", year, monthZeroBased + 1)
        val defaultRate = p.getInt("default_daily_rate", 0)
        return MonthHisab(
            dailyRate = p.getInt("${key}_rate", defaultRate),
            upadAmount = p.getInt("${key}_upad", 0),
            expensesAmount = p.getInt("${key}_exp", 0)
        )
    }

    fun saveMonthHisab(context: Context, year: Int, monthZeroBased: Int, rate: Int, upad: Int, exp: Int) {
        val p = context.getSharedPreferences(PREF_HISAB, Context.MODE_PRIVATE)
        val key = String.format(Locale.US, "%04d_%02d", year, monthZeroBased + 1)
        p.edit()
            .putInt("default_daily_rate", rate)
            .putInt("${key}_rate", rate)
            .putInt("${key}_upad", upad)
            .putInt("${key}_exp", exp)
            .apply()
    }

    fun showEditHisabDialog(
        context: Context,
        year: Int,
        monthZeroBased: Int,
        onSaved: () -> Unit
    ) {
        val cur = getMonthHisab(context, year, monthZeroBased)
        val d = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FDF2FC"))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.parseColor("#B85BB4"))
            }
        }
        root.addView(TextView(context).apply {
            text = "હિસાબ / Hisab Edit"
            setTextColor(Color.parseColor("#18111E"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f)
            setTypeface(null, Typeface.BOLD)
        })

        fun makeField(label: String, initial: Int): EditText {
            root.addView(TextView(context).apply {
                text = label
                setTextColor(Color.parseColor("#3A2942"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                setTypeface(null, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            })
            return EditText(context).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(if (initial > 0) initial.toString() else "")
                hint = "₹ 0"
                setTextColor(Color.parseColor("#18111E"))
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = dp(10).toFloat()
                    setStroke(dp(1), Color.parseColor("#D8A2D5"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
                root.addView(this)
            }
        }

        val etRate = makeField("રોજનો દર / Daily Rate (₹)", cur.dailyRate)
        val etUpad = makeField("ઉપાડ / Advance (₹)", cur.upadAmount)
        val etExp = makeField("ખર્ચી / Expenses (₹)", cur.expensesAmount)

        val saveBtn = TextView(context).apply {
            text = "Save Hisab"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(12), dp(11), dp(12), dp(11))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#A838A2"))
                cornerRadius = dp(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
            setOnClickListener {
                val r = etRate.text.toString().trim().toIntOrNull() ?: 0
                val u = etUpad.text.toString().trim().toIntOrNull() ?: 0
                val e = etExp.text.toString().trim().toIntOrNull() ?: 0
                saveMonthHisab(context, year, monthZeroBased, r, u, e)
                dialog.dismiss()
                onSaved()
            }
        }
        root.addView(saveBtn)
        dialog.setContentView(root)
        dialog.window?.setLayout((context.resources.displayMetrics.widthPixels * 0.84f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.show()
    }

    // ================= 1-TAP WHATSAPP PINK CARD EXPORT =================
    fun shareCardBitmapToWhatsApp(context: Context, bmp: Bitmap, monthLabel: String) {
        runCatching {
            val outFile = File(selfieDir(context), "hajri_card_share.png")
            FileOutputStream(outFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 95, fos)
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, "Auto Hajri Card — $monthLabel")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(shareIntent, "Share Hajri Card to WhatsApp"))
        }.onFailure {
            Toast.makeText(context, "Could not share card image", Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("MissingPermission")
    private fun quickMillDistanceLabel(context: Context, store: AttendanceStore): String {
        val cfg = store.getConfig()
        if (!cfg.isSet) return "LIVE CAMERA"
        val hasLoc = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasLoc) return "LIVE CAMERA"

        return runCatching {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return@runCatching "LIVE CAMERA"
            val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            var bestLoc: android.location.Location? = null
            for (p in providers) {
                val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
                if (bestLoc == null || loc.time > bestLoc.time) bestLoc = loc
            }
            if (bestLoc != null) {
                val dist = store.calculateDistanceMeters(bestLoc.latitude, bestLoc.longitude, cfg.lat, cfg.lng).toInt()
                "${dist}m from Mill • LIVE"
            } else {
                "LIVE CAMERA"
            }
        }.getOrDefault("LIVE CAMERA")
    }

    /**
     * Processes raw camera photo, burns anti-fake Mill GPS + Timestamp strip, saves JPEG,
     * updates AttendanceStore via applyMasterRecordOverride, schedules Selfie 2 prompt, and syncs to Firebase.
     */
    fun finalizeCapturedSelfie(
        context: Context,
        store: AttendanceStore,
        dateStr: String,
        slot: Int,
        rawFile: File,
        onComplete: (SelfieEntry?) -> Unit
    ) {
        ioExec.execute {
            val result = runCatching {
                if (!rawFile.exists() || rawFile.length() == 0L) return@runCatching null
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(rawFile.absolutePath, opts)
                var sample = 1
                while (opts.outWidth / sample > 960 || opts.outHeight / sample > 960) sample *= 2
                val decoded = BitmapFactory.decodeFile(
                    rawFile.absolutePath,
                    BitmapFactory.Options().apply { inSampleSize = sample }
                ) ?: return@runCatching null

                val nowMs = System.currentTimeMillis()
                val tsText = SimpleDateFormat("dd MMM yyyy • hh:mm:ss a", Locale.US).format(Date(nowMs))
                val distText = quickMillDistanceLabel(context, store)
                val slotLabel = if (slot == 1) "SELFIE 1 (IN • MACHINE) • $distText" else "SELFIE 2 (OUT • MACHINE) • $distText"

                val stamped = burnTimestampStrip(decoded, slotLabel, tsText)
                if (stamped !== decoded) decoded.recycle()

                val finalFile = File(selfieDir(context), "${dateStr}_slot$slot.jpg")
                FileOutputStream(finalFile).use { fos ->
                    stamped.compress(Bitmap.CompressFormat.JPEG, 82, fos)
                }

                // Compact Firebase thumbnail (~35KB)
                val thumbScale = (420f / stamped.width.coerceAtLeast(1)).coerceAtMost(1f)
                val thumb = Bitmap.createScaledBitmap(
                    stamped,
                    (stamped.width * thumbScale).toInt().coerceAtLeast(1),
                    (stamped.height * thumbScale).toInt().coerceAtLeast(1),
                    true
                )
                val baos = ByteArrayOutputStream()
                thumb.compress(Bitmap.CompressFormat.JPEG, 68, baos)
                val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                if (thumb !== stamped) thumb.recycle()
                stamped.recycle()
                runCatching { rawFile.delete() }

                val meta = JSONObject().apply {
                    put("tsText", tsText)
                    put("distText", distText)
                    put("tsMs", nowMs)
                    put("slot", slot)
                }
                context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .edit().putString("${dateStr}_s$slot", meta.toString()).apply()

                // Auto-mark Hajri in AttendanceStore using public applyMasterRecordOverride
                val totalForDay = countSelfiesForDate(context, dateStr)
                val timeShort = SimpleDateFormat("hh:mm a", Locale.US).format(Date(nowMs))
                val existing = store.getRecord(dateStr)
                val curHour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
                val isDayShift = curHour in 8..19
                val newStatus = existing?.status?.takeIf { it == "DOUBLE" } ?: "PRESENT"
                store.applyMasterRecordOverride(
                    HajriRecord(
                        date = dateStr,
                        dayMarked = if (isDayShift) true else (existing?.dayMarked ?: false),
                        dayTime = if (isDayShift) timeShort else (existing?.dayTime ?: ""),
                        nightMarked = if (!isDayShift) true else (existing?.nightMarked ?: false),
                        nightTime = if (!isDayShift) timeShort else (existing?.nightTime ?: ""),
                        status = newStatus,
                        note = if (totalForDay >= 2) "2x Machine Selfie Verified ($distText)" else "Selfie 1/2 Captured ($distText)"
                    )
                )

                // Cancel active notification/reminder for this slot immediately
                MachineSelfieDwellReceiver.cancelSelfiePrompt(context, slot)

                // After Selfie 1, automatically schedule Shift-End Selfie 2 prompt (45-30 min before end)!
                if (slot == 1) {
                    MachineSelfieDwellReceiver.scheduleShiftEndSelfie2Prompt(context, dateStr)
                }

                // Upload lightweight proof to Firebase RTDB (best-effort)
                uploadSelfieToFirebase(context, dateStr, slot, tsText, distText, nowMs, b64)

                // Trigger lightweight 60-day auto-cleanup (throttled once per day)
                cleanupExpiredSelfies(context, 60)

                SelfieEntry(slot, dateStr, tsText, distText, nowMs, finalFile)
            }.getOrNull()

            mainHandler.post { onComplete(result) }
        }
    }

    private fun burnTimestampStrip(src: Bitmap, label: String, tsText: String): Bitmap {
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(out)
        val w = out.width.toFloat()
        val h = out.height.toFloat()
        val barH = (h * 0.12f).coerceIn(58f, 118f)

        val bgPaint = Paint().apply { color = Color.argb(195, 18, 12, 22) }
        c.drawRect(0f, h - barH, w, h, bgPaint)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = (barH * 0.27f).coerceIn(16f, 29f)
        }
        c.drawText(label, w * 0.03f, h - barH * 0.56f, textPaint)

        textPaint.color = Color.parseColor("#F5C2F2")
        textPaint.textSize = (barH * 0.26f).coerceIn(15f, 27f)
        c.drawText(tsText, w * 0.03f, h - barH * 0.18f, textPaint)
        return out
    }

    /**
     * Returns dates in the given month where Selfie 1 is captured and Selfie 2 is still pending
     * (worker is currently live on the loom -> plays animated Loom-Operator in that date row!).
     */
    @SuppressLint("MissingPermission")
    private fun isCurrentlyInsideMill(context: Context, store: AttendanceStore): Boolean {
        return runCatching {
            val cfg = store.getConfig()
            if (!cfg.isSet) return@runCatching false
            val hasLoc = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (!hasLoc) return@runCatching false
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return@runCatching false
            val gpsEnabled = runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)
            if (!gpsEnabled) return@runCatching false

            val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            var best: android.location.Location? = null
            for (p in providers) {
                val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
                if (best == null || loc.time > best.time) best = loc
            }
            if (best == null) return@runCatching false

            // Layer 1: Strict fresh GPS (<= 15 min) + good accuracy (<= 80m) to stop stale/ghost working
            val ageMs = System.currentTimeMillis() - best.time
            if (ageMs > 15 * 60 * 1000L) return@runCatching false
            if (!best.accuracy.isFinite() || best.accuracy > 80f) return@runCatching false

            // Layer 2: Exact ShiftPolicy geofence check (no inflated 350m radius)
            val dist = store.calculateDistanceMeters(best.latitude, best.longitude, cfg.lat, cfg.lng)
            if (!ShiftPolicy.isInsideDutyZone(dist, best.accuracy, cfg.radiusMeters, false)) {
                return@runCatching false
            }

            // Layer 3: Cross-check Company Room Resident exclusion spot (block sleeping in room)
            val roomCfg = CompanyRoomGuard.getConfig(context)
            if (roomCfg.hasRoomPin) {
                val distToRoom = store.calculateDistanceMeters(
                    best.latitude, best.longitude, roomCfg.roomLat, roomCfg.roomLng
                )
                if (distToRoom <= roomCfg.roomRadiusMeters.coerceIn(18f, 45f)) {
                    return@runCatching false
                }
            }
            true
        }.getOrDefault(false)
    }

    // =========================================================================
    // V11.34 Working-First Rule + Master Live Control (Global + Per-Worker)
    // =========================================================================

    fun getGlobalSelfieMode(context: Context): String {
        val prefs = context.getSharedPreferences(PREF_SELFIE_RULES, Context.MODE_PRIVATE)
        val raw = prefs.getString("global_mode", MODE_OPTIONAL) ?: MODE_OPTIONAL
        return if (raw in setOf(MODE_OPTIONAL, MODE_PENDING_TAG, MODE_STRICT)) raw else MODE_OPTIONAL
    }

    fun getGlobalSelfieModeLabel(mode: String): String = when (mode) {
        MODE_PENDING_TAG -> "🟡 Working + 📷! Pending Tag"
        MODE_STRICT -> "🔴 Strict Selfie Required"
        else -> "🟢 Selfie Optional (Working First)"
    }

    fun getWorkerPolicyLabel(policy: String): String = when (policy) {
        POLICY_EXEMPT -> "🔓 Selfie Free"
        POLICY_MANDATORY -> "🔒 Selfie Mandatory"
        else -> "🌐 Follow Global"
    }

    fun nextWorkerPolicy(current: String): String = when (current) {
        POLICY_GLOBAL -> POLICY_EXEMPT
        POLICY_EXEMPT -> POLICY_MANDATORY
        else -> POLICY_GLOBAL
    }

    fun getLocalWorkerOverride(context: Context, deviceId: String): WorkerSelfieOverride {
        val prefs = context.getSharedPreferences(PREF_SELFIE_RULES, Context.MODE_PRIVATE)
        val raw = prefs.getString("worker_$deviceId", null) ?: return WorkerSelfieOverride()
        return runCatching {
            val j = JSONObject(raw)
            WorkerSelfieOverride(
                selfiePolicy = j.optString("selfiePolicy", POLICY_GLOBAL),
                forceWorkingDate = j.optString("forceWorkingDate", ""),
                forceStopDate = j.optString("forceStopDate", "")
            )
        }.getOrDefault(WorkerSelfieOverride())
    }

    private fun cacheWorkerOverrideLocal(context: Context, deviceId: String, ov: WorkerSelfieOverride) {
        val prefs = context.getSharedPreferences(PREF_SELFIE_RULES, Context.MODE_PRIVATE)
        val j = JSONObject().apply {
            put("selfiePolicy", ov.selfiePolicy)
            put("forceWorkingDate", ov.forceWorkingDate)
            put("forceStopDate", ov.forceStopDate)
        }
        prefs.edit().putString("worker_$deviceId", j.toString()).apply()
    }

    fun isWorkerSelfieExempt(context: Context, deviceId: String): Boolean {
        return getLocalWorkerOverride(context, deviceId).selfiePolicy == POLICY_EXEMPT
    }

    fun setGlobalSelfieMode(
        context: Context,
        mode: String,
        onDone: ((Boolean) -> Unit)? = null
    ) {
        val clean = if (mode in setOf(MODE_OPTIONAL, MODE_PENDING_TAG, MODE_STRICT)) mode else MODE_OPTIONAL
        context.getSharedPreferences(PREF_SELFIE_RULES, Context.MODE_PRIVATE)
            .edit().putString("global_mode", clean).apply()
        ioExec.execute {
            val ok = runCatching {
                val url = URL("$RTDB_BASE/machine_selfie_rules/global.json")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "PUT"
                    connectTimeout = 8000
                    readTimeout = 8000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                val body = JSONObject().apply {
                    put("mode", clean)
                    put("showWorkingWithoutSelfie", clean != MODE_STRICT)
                    put("updatedAt", System.currentTimeMillis())
                }.toString()
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                conn.disconnect()
                code in 200..299
            }.getOrDefault(false)
            if (onDone != null) mainHandler.post { onDone(ok) }
        }
    }

    fun saveWorkerSelfieOverride(
        context: Context,
        workerDeviceId: String,
        override: WorkerSelfieOverride,
        onDone: ((Boolean) -> Unit)? = null
    ) {
        cacheWorkerOverrideLocal(context, workerDeviceId, override)
        ioExec.execute {
            val ok = runCatching {
                val url = URL("$RTDB_BASE/machine_selfie_rules/workers/$workerDeviceId.json")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "PUT"
                    connectTimeout = 8000
                    readTimeout = 8000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                val body = JSONObject().apply {
                    put("selfiePolicy", override.selfiePolicy)
                    put("forceWorkingDate", override.forceWorkingDate)
                    put("forceStopDate", override.forceStopDate)
                    put("updatedAt", System.currentTimeMillis())
                }.toString()
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                conn.disconnect()
                code in 200..299
            }.getOrDefault(false)
            if (onDone != null) mainHandler.post { onDone(ok) }
        }
    }

    fun fetchAndCacheRulesForWorker(
        context: Context,
        deviceId: String,
        onLoaded: (() -> Unit)? = null
    ) {
        ioExec.execute {
            var changed = false
            val prefs = context.getSharedPreferences(PREF_SELFIE_RULES, Context.MODE_PRIVATE)
            runCatching {
                val gUrl = URL("$RTDB_BASE/machine_selfie_rules/global.json")
                val gConn = (gUrl.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 7000
                    readTimeout = 7000
                }
                val txt = gConn.inputStream.bufferedReader().use { it.readText() }
                gConn.disconnect()
                if (txt != "null" && txt.isNotBlank()) {
                    val mode = JSONObject(txt).optString("mode", MODE_OPTIONAL)
                    if (mode in setOf(MODE_OPTIONAL, MODE_PENDING_TAG, MODE_STRICT)) {
                        if (prefs.getString("global_mode", MODE_OPTIONAL) != mode) changed = true
                        prefs.edit().putString("global_mode", mode).apply()
                    }
                }
            }
            if (deviceId.isNotBlank()) {
                runCatching {
                    val wUrl = URL("$RTDB_BASE/machine_selfie_rules/workers/$deviceId.json")
                    val wConn = (wUrl.openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 7000
                        readTimeout = 7000
                    }
                    val txt = wConn.inputStream.bufferedReader().use { it.readText() }
                    wConn.disconnect()
                    val ov = if (txt == "null" || txt.isBlank()) {
                        WorkerSelfieOverride()
                    } else {
                        val j = JSONObject(txt)
                        WorkerSelfieOverride(
                            selfiePolicy = j.optString("selfiePolicy", POLICY_GLOBAL),
                            forceWorkingDate = j.optString("forceWorkingDate", ""),
                            forceStopDate = j.optString("forceStopDate", "")
                        )
                    }
                    val prev = getLocalWorkerOverride(context, deviceId)
                    if (prev != ov) changed = true
                    cacheWorkerOverrideLocal(context, deviceId, ov)
                }
            }
            if (changed && onLoaded != null) mainHandler.post { onLoaded() }
        }
    }

    fun fetchAllSelfieRulesMap(
        context: Context,
        onLoaded: ((SelfieRulesSnapshot) -> Unit)? = null
    ) {
        ioExec.execute {
            val snap = runCatching {
                val url = URL("$RTDB_BASE/machine_selfie_rules.json")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 8000
                }
                val txt = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                if (txt == "null" || txt.isBlank()) {
                    SelfieRulesSnapshot(globalMode = getGlobalSelfieMode(context))
                } else {
                    val root = JSONObject(txt)
                    val gMode = root.optJSONObject("global")?.optString("mode", MODE_OPTIONAL) ?: MODE_OPTIONAL
                    val cleanMode = if (gMode in setOf(MODE_OPTIONAL, MODE_PENDING_TAG, MODE_STRICT)) gMode else MODE_OPTIONAL
                    val prefs = context.getSharedPreferences(PREF_SELFIE_RULES, Context.MODE_PRIVATE)
                    prefs.edit().putString("global_mode", cleanMode).apply()
                    val map = mutableMapOf<String, WorkerSelfieOverride>()
                    val wObj = root.optJSONObject("workers")
                    if (wObj != null) {
                        val keys = wObj.keys()
                        while (keys.hasNext()) {
                            val devId = keys.next()
                            val j = wObj.optJSONObject(devId) ?: continue
                            val ov = WorkerSelfieOverride(
                                selfiePolicy = j.optString("selfiePolicy", POLICY_GLOBAL),
                                forceWorkingDate = j.optString("forceWorkingDate", ""),
                                forceStopDate = j.optString("forceStopDate", "")
                            )
                            map[devId] = ov
                            cacheWorkerOverrideLocal(context, devId, ov)
                        }
                    }
                    SelfieRulesSnapshot(globalMode = cleanMode, overrides = map)
                }
            }.getOrDefault(SelfieRulesSnapshot(globalMode = getGlobalSelfieMode(context)))
            if (onLoaded != null) mainHandler.post { onLoaded(snap) }
        }
    }

    fun fetchTodaySelfiePresenceMap(
        dateStr: String,
        onLoaded: (Map<String, Pair<Boolean, Boolean>>) -> Unit
    ) {
        ioExec.execute {
            val out = mutableMapOf<String, Pair<Boolean, Boolean>>()
            runCatching {
                val url = URL("$RTDB_BASE/machine_selfies.json")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 9000
                    readTimeout = 9000
                }
                val txt = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                if (txt != "null" && txt.isNotBlank()) {
                    val root = JSONObject(txt)
                    val devKeys = root.keys()
                    while (devKeys.hasNext()) {
                        val devId = devKeys.next()
                        val dateObj = root.optJSONObject(devId)?.optJSONObject(dateStr) ?: continue
                        val s1 = (dateObj.optJSONObject("s1")?.optString("imgB64", "") ?: "").isNotBlank()
                        val s2 = (dateObj.optJSONObject("s2")?.optString("imgB64", "") ?: "").isNotBlank()
                        out[devId] = Pair(s1, s2)
                    }
                }
            }
            mainHandler.post { onLoaded(out) }
        }
    }

    /**
     * V11.34 Rule: Returns Today's date as active Loom + "working...." whenever worker is on duty
     * (even if worker has NOT uploaded Selfie 1 yet!), controlled by Master's Global Mode & Per-Worker Override.
     */
    fun getActiveLoomDatesForMonth(
        context: Context,
        year: Int,
        monthZeroBased: Int,
        store: AttendanceStore? = null
    ): Set<String> {
        val activeStore = store ?: AttendanceStore(context)
        val todayStr = activeStore.todayStr()
        val prefix = String.format(Locale.US, "%04d-%02d-", year, monthZeroBased + 1)
        if (!todayStr.startsWith(prefix)) return emptySet()

        val devId = runCatching { FirebaseSyncManager.get(context).deviceId() }.getOrDefault("")
        val ov = if (devId.isNotBlank()) getLocalWorkerOverride(context, devId) else WorkerSelfieOverride()
        if (ov.forceStopDate == todayStr) return emptySet()

        val hasS2 = getSelfieEntry(context, todayStr, 2) != null
        if (hasS2) return emptySet()

        val rec = activeStore.getRecord(todayStr)
        if (rec?.status == "ABSENT") return emptySet()

        if (ov.forceWorkingDate == todayStr) return setOf(todayStr)

        val hasS1 = getSelfieEntry(context, todayStr, 1) != null
        val globalMode = getGlobalSelfieMode(context)
        val strictRequired = (ov.selfiePolicy == POLICY_MANDATORY) ||
            (ov.selfiePolicy == POLICY_GLOBAL && globalMode == MODE_STRICT)
        if (strictRequired) {
            return if (hasS1 && isCurrentlyInsideMill(context, activeStore)) setOf(todayStr) else emptySet()
        }

        // V11.35 Anti-False Working Guard:
        // Never show working.... if worker left the mill (stale GPS / completed PRESENT shift at home).
        val isAtMill = isCurrentlyInsideMill(context, activeStore)
        if (!isAtMill) return emptySet()

        val isLiveWorkingStatus = (rec?.status in setOf("WORKING", "WORKING_DOUBLE")) ||
            (activeStore.getLiveDwellStatusText() != null)
        // If shift already locked as PRESENT/DOUBLE/SHIFT_CHANGE, only show working.... if Selfie 1 is open
        // or a new live dwell (double shift) is actively running.
        val isCompletedShiftStatus = rec?.status in setOf("PRESENT", "DOUBLE", "DOUBLE_DUTY", "SHIFT_CHANGE")
        return if (isLiveWorkingStatus || hasS1 || !isCompletedShiftStatus) setOf(todayStr) else emptySet()
    }

    /**
     * Returns Today's date if worker is actively working WITHOUT Selfie 1 uploaded
     * (unless Master exempted this worker with Selfie Free).
     */
    fun getPendingSelfieDatesForMonth(
        context: Context,
        year: Int,
        monthZeroBased: Int,
        store: AttendanceStore? = null
    ): Set<String> {
        val activeDates = getActiveLoomDatesForMonth(context, year, monthZeroBased, store)
        if (activeDates.isEmpty()) return emptySet()
        val todayStr = (store ?: AttendanceStore(context)).todayStr()
        if (todayStr !in activeDates) return emptySet()
        val devId = runCatching { FirebaseSyncManager.get(context).deviceId() }.getOrDefault("")
        if (devId.isNotBlank() && isWorkerSelfieExempt(context, devId)) return emptySet()
        val hasS1 = getSelfieEntry(context, todayStr, 1) != null
        return if (!hasS1) setOf(todayStr) else emptySet()
    }

    /**
     * Master-side helper to compute (activeLoomDates, pendingSelfieDates) for any remote worker on Today.
     */
    fun computeRemoteWorkerLoomState(
        year: Int,
        monthZeroBased: Int,
        todayStr: String,
        todayRecordStatus: String?,
        insideZone: Boolean,
        hasSelfie1: Boolean,
        hasSelfie2: Boolean,
        globalMode: String,
        override: WorkerSelfieOverride,
        lastActiveDate: String = todayStr,
        isResident: Boolean = false
    ): Pair<Set<String>, Set<String>> {
        val prefix = String.format(Locale.US, "%04d-%02d-", year, monthZeroBased + 1)
        if (!todayStr.startsWith(prefix)) return Pair(emptySet(), emptySet())
        if (override.forceStopDate == todayStr) return Pair(emptySet(), emptySet())
        if (hasSelfie2 || todayRecordStatus == "ABSENT") return Pair(emptySet(), emptySet())

        val isWorking = if (override.forceWorkingDate == todayStr) {
            true
        } else {
            // V11.35 Anti-False Working Guard (Master side):
            // Must be active today AND physically insideZone; block room residents without active WORKING/Selfie 1
            if (lastActiveDate.isNotBlank() && lastActiveDate != todayStr) {
                false
            } else if (!insideZone) {
                false
            } else if (isResident && todayRecordStatus !in setOf("WORKING", "WORKING_DOUBLE") && !hasSelfie1) {
                false
            } else {
                val strictRequired = (override.selfiePolicy == POLICY_MANDATORY) ||
                    (override.selfiePolicy == POLICY_GLOBAL && globalMode == MODE_STRICT)
                if (strictRequired) {
                    hasSelfie1
                } else {
                    val isLiveWorking = todayRecordStatus in setOf("WORKING", "WORKING_DOUBLE")
                    val isCompleted = todayRecordStatus in setOf("PRESENT", "DOUBLE", "DOUBLE_DUTY", "SHIFT_CHANGE")
                    hasSelfie1 || isLiveWorking || !isCompleted
                }
            }
        }
        if (!isWorking) return Pair(emptySet(), emptySet())
        val pending = if (!hasSelfie1 && override.selfiePolicy != POLICY_EXEMPT) setOf(todayStr) else emptySet()
        return Pair(setOf(todayStr), pending)
    }

    /**
     * Auto-deletes machine selfies older than [retentionDays] (default 60 days = 2 months)
     * from BOTH local phone storage and Firebase RTDB. AttendanceStore P/A/Hisab stay untouched.
     */
    fun cleanupExpiredSelfies(context: Context, retentionDays: Int = 60, force: Boolean = false) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val todayKey = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        if (!force && prefs.getString("last_cleanup_date", "") == todayKey) return

        ioExec.execute {
            runCatching {
                val cutoffCal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -retentionDays) }
                val cutoffDateStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cutoffCal.time)
                val expiredDates = mutableSetOf<String>()
                val dateRegex = Regex("^(\\d{4}-\\d{2}-\\d{2})_(slot|s)[12].*$")

                // 1. Delete expired local JPEG files
                selfieDir(appCtx).listFiles()?.forEach { file ->
                    val m = dateRegex.matchEntire(file.name)
                    val dStr = m?.groupValues?.getOrNull(1)
                    if (dStr != null && dStr < cutoffDateStr) {
                        expiredDates.add(dStr)
                        runCatching { file.delete() }
                    }
                }

                // 2. Remove expired metadata keys from SharedPreferences
                val editor = prefs.edit()
                prefs.all.keys.forEach { key ->
                    val m = dateRegex.matchEntire(key)
                    val dStr = m?.groupValues?.getOrNull(1)
                    if (dStr != null && dStr < cutoffDateStr) {
                        expiredDates.add(dStr)
                        editor.remove(key)
                    }
                }
                editor.putString("last_cleanup_date", todayKey).apply()

                // 3. Delete expired dates from Firebase RTDB (best-effort)
                val deviceId = FirebaseSyncManager.get(appCtx).getLocalProfile().deviceId
                if (deviceId.isNotBlank() && expiredDates.isNotEmpty()) {
                    expiredDates.forEach { oldDate ->
                        runCatching {
                            val url = URL("$RTDB_BASE/machine_selfies/$deviceId/$oldDate.json")
                            val conn = (url.openConnection() as HttpURLConnection).apply {
                                requestMethod = "DELETE"
                                connectTimeout = 6000
                                readTimeout = 6000
                            }
                            conn.responseCode
                            conn.disconnect()
                        }
                    }
                }
            }
        }
    }

    private fun uploadSelfieToFirebase(
        context: Context,
        dateStr: String,
        slot: Int,
        tsText: String,
        distText: String,
        tsMs: Long,
        b64: String
    ) {
        runCatching {
            val deviceId = FirebaseSyncManager.get(context).getLocalProfile().deviceId
            if (deviceId.isBlank()) return@runCatching
            val url = URL("$RTDB_BASE/machine_selfies/$deviceId/$dateStr/s$slot.json")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                connectTimeout = 8000
                readTimeout = 8000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            val payload = JSONObject().apply {
                put("slot", slot)
                put("tsText", tsText)
                put("distText", distText)
                put("tsMs", tsMs)
                put("imgB64", b64)
            }.toString()
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            conn.responseCode
            conn.disconnect()
        }
    }

    /**
     * Local Worker Selfie Proof Window (opens on 2nd tap of a selected date row).
     */
    fun showSelfieProofWindow(
        context: Context,
        dateStr: String,
        allowCapture: Boolean,
        onRequestCapture: (slot: Int) -> Unit
    ) {
        val d = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.setCanceledOnTouchOutside(true)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FDF2FC"))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.parseColor("#B85BB4"))
            }
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(TextView(context).apply {
            text = "Machine Selfies • $dateStr"
            setTextColor(Color.parseColor("#18111E"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        headerRow.addView(TextView(context).apply {
            text = "✕"
            setTextColor(Color.parseColor("#5B2A59"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), dp(2), dp(4), dp(2))
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(headerRow)

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        listOf(1 to "Selfie 1 • Shift IN (With Machine)", 2 to "Selfie 2 • Shift OUT (With Machine)").forEach { (slot, title) ->
            val entry = getSelfieEntry(context, dateStr, slot)
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), Color.parseColor("#E5B8E3"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }

            card.addView(TextView(context).apply {
                text = title
                setTextColor(Color.parseColor("#18111E"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                setTypeface(null, Typeface.BOLD)
            })

            if (entry?.localFile != null && entry.localFile.exists()) {
                val bmp = BitmapFactory.decodeFile(entry.localFile.absolutePath)
                if (bmp != null) {
                    card.addView(ImageView(context).apply {
                        setImageBitmap(bmp)
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(185)
                        ).apply { topMargin = dp(8) }
                    })
                }
                card.addView(TextView(context).apply {
                    text = "🕒 ${entry.timestampText}  •  ${entry.distanceText}"
                    setTextColor(Color.parseColor("#0B4F2C"))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) }
                })
                if (allowCapture) {
                    card.addView(TextView(context).apply {
                        text = "Retake Selfie $slot"
                        gravity = Gravity.CENTER
                        setTextColor(Color.parseColor("#7A2576"))
                        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                        setTypeface(null, Typeface.BOLD)
                        setPadding(dp(8), dp(6), dp(8), dp(4))
                        setOnClickListener {
                            dialog.dismiss()
                            onRequestCapture(slot)
                        }
                    })
                }
            } else {
                card.addView(TextView(context).apply {
                    text = "Not captured yet"
                    setTextColor(Color.parseColor("#6B7280"))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(4) }
                })
                if (allowCapture) {
                    card.addView(TextView(context).apply {
                        text = "📷 Take Selfie $slot with Machine"
                        gravity = Gravity.CENTER
                        setTextColor(Color.WHITE)
                        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                        setTypeface(null, Typeface.BOLD)
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        background = GradientDrawable().apply {
                            setColor(Color.parseColor("#A838A2"))
                            cornerRadius = dp(10).toFloat()
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = dp(8) }
                        setOnClickListener {
                            dialog.dismiss()
                            onRequestCapture(slot)
                        }
                    })
                }
            }
            list.addView(card)
        }

        scroll.addView(list)
        root.addView(scroll)
        dialog.setContentView(root)
        dialog.window?.setLayout((context.resources.displayMetrics.widthPixels * 0.88f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.show()
    }

    /**
     * Master App Full Photo Control Window (V11.31):
     * - View Selfie 1 & Selfie 2 with Timestamp + Mill GPS distance
     * - Tap photo or Zoom button for Full-Screen Zoom inspection
     * - 1-Tap Share to WhatsApp
     * - 1-Tap Delete fake/wrong photo from Firebase RTDB
     * - 1-Tap Request Fresh Selfie (triggers Front Camera prompt on Worker's phone)
     * - 1-Tap Direct Attendance Control (Approve P / Double PP / Absent A / Clear)
     */
    fun showRemoteWorkerSelfieWindow(
        context: Context,
        workerDeviceId: String,
        workerName: String,
        dateStr: String,
        onApplyAttendanceStatus: ((newStatus: String) -> Unit)? = null,
        onPhotoMutated: (() -> Unit)? = null
    ) {
        Toast.makeText(context, "Loading Machine Selfies for $workerName ($dateStr)...", Toast.LENGTH_SHORT).show()
        ioExec.execute {
            val json = runCatching {
                val url = URL("$RTDB_BASE/machine_selfies/$workerDeviceId/$dateStr.json")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 8000
                }
                val txt = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                if (txt == "null" || txt.isBlank()) null else JSONObject(txt)
            }.getOrNull()

            mainHandler.post {
                val d = context.resources.displayMetrics.density
                fun dp(v: Int) = (v * d).toInt()
                fun pill(fill: String, radiusDp: Int = 10, stroke: String? = null): GradientDrawable {
                    return GradientDrawable().apply {
                        setColor(Color.parseColor(fill))
                        cornerRadius = dp(radiusDp).toFloat()
                        if (stroke != null) setStroke(dp(1), Color.parseColor(stroke))
                    }
                }

                val dialog = Dialog(context)
                dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
                dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                dialog.setCanceledOnTouchOutside(true)

                val root = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(14), dp(14), dp(14), dp(14))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#FDF2FC"))
                        cornerRadius = dp(18).toFloat()
                        setStroke(dp(1), Color.parseColor("#B85BB4"))
                    }
                }

                val headerRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                headerRow.addView(TextView(context).apply {
                    text = "👑 $workerName • $dateStr"
                    setTextColor(Color.parseColor("#18111E"))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f)
                    setTypeface(null, Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                headerRow.addView(TextView(context).apply {
                    text = "✕"
                    setTextColor(Color.parseColor("#5B2A59"))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
                    setTypeface(null, Typeface.BOLD)
                    setPadding(dp(8), dp(2), dp(4), dp(2))
                    setOnClickListener { dialog.dismiss() }
                })
                root.addView(headerRow)

                if (onApplyAttendanceStatus != null) {
                    val statusRow = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = dp(10) }
                    }
                    listOf(
                        Triple("✅ P", "PRESENT_DAY", "#0B3D91"),
                        Triple("⚡ PP", "DOUBLE", "#4C1D95"),
                        Triple("❌ A", "ABSENT", "#991B1B"),
                        Triple("🗑️ Clear", "CLEAR", "#475569")
                    ).forEachIndexed { idx, (label, statusCode, bgHex) ->
                        statusRow.addView(TextView(context).apply {
                            text = label
                            gravity = Gravity.CENTER
                            setTextColor(Color.WHITE)
                            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                            setTypeface(null, Typeface.BOLD)
                            setPadding(dp(4), dp(8), dp(4), dp(8))
                            background = pill(bgHex, 9)
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                if (idx > 0) leftMargin = dp(5)
                            }
                            setOnClickListener {
                                dialog.dismiss()
                                onApplyAttendanceStatus(statusCode)
                            }
                        })
                    }
                    root.addView(statusRow)
                }

                // V11.34 Master Live Control Row: Force Working / Stop Working + Per-Worker Selfie Policy
                var curOv = getLocalWorkerOverride(context, workerDeviceId)
                val controlRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8) }
                }
                val isForcedToday = curOv.forceWorkingDate == dateStr
                val btnForceWork = TextView(context).apply {
                    text = if (isForcedToday) "⏹ Stop Working" else "▶ Force Working"
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                    setTypeface(null, Typeface.BOLD)
                    setPadding(dp(6), dp(8), dp(6), dp(8))
                    background = pill(if (isForcedToday) "#B45309" else "#059669", 9)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                btnForceWork.setOnClickListener {
                    val nowForced = curOv.forceWorkingDate == dateStr
                    curOv = if (nowForced) {
                        curOv.copy(forceWorkingDate = "", forceStopDate = dateStr)
                    } else {
                        curOv.copy(forceWorkingDate = dateStr, forceStopDate = "")
                    }
                    saveWorkerSelfieOverride(context, workerDeviceId, curOv) { ok ->
                        btnForceWork.text = if (curOv.forceWorkingDate == dateStr) "⏹ Stop Working" else "▶ Force Working"
                        btnForceWork.background = pill(if (curOv.forceWorkingDate == dateStr) "#B45309" else "#059669", 9)
                        Toast.makeText(
                            context,
                            if (ok) {
                                if (curOv.forceWorkingDate == dateStr) "▶ $workerName live working ON ($dateStr)"
                                else "⏹ $workerName live working STOPPED ($dateStr)"
                            } else "Firebase sync error",
                            Toast.LENGTH_SHORT
                        ).show()
                        onPhotoMutated?.invoke()
                    }
                }
                val btnPolicy = TextView(context).apply {
                    text = getWorkerPolicyLabel(curOv.selfiePolicy)
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                    setTypeface(null, Typeface.BOLD)
                    setPadding(dp(6), dp(8), dp(6), dp(8))
                    background = pill(
                        when (curOv.selfiePolicy) {
                            POLICY_EXEMPT -> "#0F766E"
                            POLICY_MANDATORY -> "#BE123C"
                            else -> "#334155"
                        }, 9
                    )
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        leftMargin = dp(6)
                    }
                }
                btnPolicy.setOnClickListener {
                    val nextPol = nextWorkerPolicy(curOv.selfiePolicy)
                    curOv = curOv.copy(selfiePolicy = nextPol)
                    saveWorkerSelfieOverride(context, workerDeviceId, curOv) { ok ->
                        btnPolicy.text = getWorkerPolicyLabel(nextPol)
                        btnPolicy.background = pill(
                            when (nextPol) {
                                POLICY_EXEMPT -> "#0F766E"
                                POLICY_MANDATORY -> "#BE123C"
                                else -> "#334155"
                            }, 9
                        )
                        Toast.makeText(
                            context,
                            if (ok) "$workerName -> ${getWorkerPolicyLabel(nextPol)}" else "Firebase sync error",
                            Toast.LENGTH_SHORT
                        ).show()
                        onPhotoMutated?.invoke()
                    }
                }
                controlRow.addView(btnForceWork)
                controlRow.addView(btnPolicy)
                root.addView(controlRow)

                val hasS1 = (json?.optJSONObject("s1")?.optString("imgB64", "") ?: "").isNotBlank()
                val reqSlot = if (!hasS1) 1 else 2
                root.addView(TextView(context).apply {
                    text = "📷 Request Fresh Selfie $reqSlot (Worker Front Camera)"
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
                    setTypeface(null, Typeface.BOLD)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    background = pill("#7E22CE", 10)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8) }
                    setOnClickListener {
                        sendMasterSelfieRequest(context, workerDeviceId, dateStr, reqSlot) { ok ->
                            Toast.makeText(
                                context,
                                if (ok) "📷 Fresh Selfie $reqSlot request sent to $workerName!" else "Network error sending request",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                })

                val scroll = ScrollView(context).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(10) }
                }
                val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

                listOf(Triple("s1", 1, "Selfie 1 • Shift IN (Machine)"), Triple("s2", 2, "Selfie 2 • Shift OUT (Machine)")).forEach { (key, slotNum, title) ->
                    val slotObj = json?.optJSONObject(key)
                    val card = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(10), dp(10), dp(10), dp(10))
                        background = GradientDrawable().apply {
                            setColor(Color.WHITE)
                            cornerRadius = dp(12).toFloat()
                            setStroke(dp(1), Color.parseColor("#E5B8E3"))
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(10) }
                    }
                    card.addView(TextView(context).apply {
                        text = title
                        setTextColor(Color.parseColor("#18111E"))
                        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                        setTypeface(null, Typeface.BOLD)
                    })

                    val b64 = slotObj?.optString("imgB64", "") ?: ""
                    if (b64.isNotBlank()) {
                        val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
                        val bmp = if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size) else null
                        if (bmp != null) {
                            card.addView(ImageView(context).apply {
                                setImageBitmap(bmp)
                                scaleType = ImageView.ScaleType.CENTER_CROP
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, dp(185)
                                ).apply { topMargin = dp(8) }
                                setOnClickListener {
                                    showFullScreenSelfieZoom(context, bmp, "$workerName • $dateStr • $title")
                                }
                            })
                        }
                        val tsText = slotObj?.optString("tsText", "") ?: ""
                        val distText = slotObj?.optString("distText", "LIVE") ?: "LIVE"
                        card.addView(TextView(context).apply {
                            text = "🕒 $tsText  •  $distText"
                            setTextColor(Color.parseColor("#0B4F2C"))
                            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { topMargin = dp(6) }
                        })

                        val btnRow = LinearLayout(context).apply {
                            orientation = LinearLayout.HORIZONTAL
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { topMargin = dp(8) }
                        }
                        if (bmp != null) {
                            btnRow.addView(TextView(context).apply {
                                text = "🔍 Zoom"
                                gravity = Gravity.CENTER
                                setTextColor(Color.parseColor("#1E1B4B"))
                                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                                setTypeface(null, Typeface.BOLD)
                                setPadding(dp(6), dp(7), dp(6), dp(7))
                                background = pill("#EEF2FF", 8, "#C7D2FE")
                                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                                setOnClickListener {
                                    showFullScreenSelfieZoom(context, bmp, "$workerName • $dateStr • $title")
                                }
                            })
                            btnRow.addView(TextView(context).apply {
                                text = "📤 Share"
                                gravity = Gravity.CENTER
                                setTextColor(Color.parseColor("#065F46"))
                                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                                setTypeface(null, Typeface.BOLD)
                                setPadding(dp(6), dp(7), dp(6), dp(7))
                                background = pill("#ECFDF5", 8, "#A7F3D0")
                                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                    leftMargin = dp(6)
                                }
                                setOnClickListener {
                                    shareCardBitmapToWhatsApp(context, bmp, "$workerName $dateStr Selfie $slotNum")
                                }
                            })
                        }
                        btnRow.addView(TextView(context).apply {
                            text = "🗑️ Delete"
                            gravity = Gravity.CENTER
                            setTextColor(Color.parseColor("#991B1B"))
                            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                            setTypeface(null, Typeface.BOLD)
                            setPadding(dp(6), dp(7), dp(6), dp(7))
                            background = pill("#FEF2F2", 8, "#FECACA")
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                if (bmp != null) leftMargin = dp(6)
                            }
                            setOnClickListener {
                                deleteRemoteWorkerSelfie(workerDeviceId, dateStr, slotNum) { ok ->
                                    Toast.makeText(
                                        context,
                                        if (ok) "🗑️ Selfie $slotNum deleted from Cloud!" else "Delete failed",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    if (ok) {
                                        dialog.dismiss()
                                        onPhotoMutated?.invoke()
                                        showRemoteWorkerSelfieWindow(
                                            context, workerDeviceId, workerName, dateStr,
                                            onApplyAttendanceStatus, onPhotoMutated
                                        )
                                    }
                                }
                            }
                        })
                        card.addView(btnRow)
                    } else {
                        card.addView(TextView(context).apply {
                            text = "No selfie uploaded for $dateStr"
                            setTextColor(Color.parseColor("#6B7280"))
                            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { topMargin = dp(4) }
                        })
                    }
                    list.addView(card)
                }

                scroll.addView(list)
                root.addView(scroll)
                dialog.setContentView(root)
                dialog.window?.setLayout((context.resources.displayMetrics.widthPixels * 0.90f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
                dialog.show()
            }
        }
    }

    fun showFullScreenSelfieZoom(context: Context, bmp: Bitmap, title: String) {
        val d = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val dlg = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F0090D16"))
            setPadding(dp(12), dp(24), dp(12), dp(18))
        }
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(TextView(context).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        topRow.addView(TextView(context).apply {
            text = "📤 Share"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#059669"))
                cornerRadius = dp(8).toFloat()
            }
            setOnClickListener { shareCardBitmapToWhatsApp(context, bmp, title) }
        })
        topRow.addView(TextView(context).apply {
            text = "  ✕  "
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(6), dp(4), dp(4), dp(4))
            setOnClickListener { dlg.dismiss() }
        })
        root.addView(topRow)

        root.addView(ImageView(context).apply {
            setImageBitmap(bmp)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(10) }
            setOnClickListener { dlg.dismiss() }
        })
        dlg.setContentView(root)
        dlg.show()
    }

    fun deleteRemoteWorkerSelfie(
        workerDeviceId: String,
        dateStr: String,
        slot: Int,
        onComplete: (Boolean) -> Unit
    ) {
        ioExec.execute {
            val ok = runCatching {
                val url = URL("$RTDB_BASE/machine_selfies/$workerDeviceId/$dateStr/s$slot.json")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "DELETE"
                    connectTimeout = 8000
                    readTimeout = 8000
                }
                val code = conn.responseCode
                conn.disconnect()
                code in 200..299
            }.getOrDefault(false)
            mainHandler.post { onComplete(ok) }
        }
    }

    fun sendMasterSelfieRequest(
        context: Context,
        workerDeviceId: String,
        dateStr: String,
        slot: Int,
        onComplete: (Boolean) -> Unit
    ) {
        ioExec.execute {
            val ok = runCatching {
                val url = URL("$RTDB_BASE/machine_selfie_requests/$workerDeviceId.json")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "PUT"
                    connectTimeout = 8000
                    readTimeout = 8000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                val payload = JSONObject().apply {
                    put("dateStr", dateStr)
                    put("slot", slot)
                    put("tsMs", System.currentTimeMillis())
                    put("by", "Master")
                }.toString()
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                conn.disconnect()
                code in 200..299
            }.getOrDefault(false)
            mainHandler.post { onComplete(ok) }
        }
    }

    fun checkPendingMasterSelfieRequest(
        context: Context,
        store: AttendanceStore,
        onOpenFrontCamera: ((dateStr: String, slot: Int) -> Unit)?
    ) {
        val appCtx = context.applicationContext
        ioExec.execute {
            runCatching {
                val deviceId = FirebaseSyncManager.get(appCtx).getLocalProfile().deviceId
                if (deviceId.isBlank()) return@runCatching
                val url = URL("$RTDB_BASE/machine_selfie_requests/$deviceId.json")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 7000
                    readTimeout = 7000
                }
                val txt = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                if (txt == "null" || txt.isBlank()) return@runCatching
                val obj = JSONObject(txt)
                val tsMs = obj.optLong("tsMs", 0L)
                val slot = obj.optInt("slot", 1).coerceIn(1, 2)
                val todayStr = store.todayStr()
                runCatching {
                    val delConn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "DELETE"
                        connectTimeout = 6000
                        readTimeout = 6000
                    }
                    delConn.responseCode
                    delConn.disconnect()
                }
                if (System.currentTimeMillis() - tsMs > 12 * 60 * 60 * 1000L) return@runCatching

                if (onOpenFrontCamera != null) {
                    mainHandler.post {
                        Toast.makeText(appCtx, "👑 Master ne Fresh Machine Selfie $slot maangi hai!", Toast.LENGTH_LONG).show()
                        onOpenFrontCamera(todayStr, slot)
                    }
                } else {
                    MachineSelfieDwellReceiver.postMasterSelfieRequestNotification(appCtx, todayStr, slot)
                }
            }
        }
    }

    fun showAllWorkersTodaySelfiesWindow(
        context: Context,
        workers: List<Pair<String, String>>,
        todayStr: String,
        onOpenWorkerPhotoControl: (deviceId: String, workerName: String, dateStr: String) -> Unit
    ) {
        Toast.makeText(context, "Loading Today's Machine Selfies ($todayStr)...", Toast.LENGTH_SHORT).show()
        ioExec.execute {
            val allJson = runCatching {
                val url = URL("$RTDB_BASE/machine_selfies.json")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 9000
                    readTimeout = 9000
                }
                val txt = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                if (txt == "null" || txt.isBlank()) null else JSONObject(txt)
            }.getOrNull()

            mainHandler.post {
                val d = context.resources.displayMetrics.density
                fun dp(v: Int) = (v * d).toInt()
                fun pill(fill: String, radiusDp: Int = 10): GradientDrawable {
                    return GradientDrawable().apply {
                        setColor(Color.parseColor(fill))
                        cornerRadius = dp(radiusDp).toFloat()
                    }
                }

                val dlg = Dialog(context)
                dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
                dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                dlg.setCanceledOnTouchOutside(true)

                val root = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(14), dp(14), dp(14), dp(14))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#F8FAFC"))
                        cornerRadius = dp(18).toFloat()
                        setStroke(dp(1), Color.parseColor("#CBD5E1"))
                    }
                }

                val hRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                hRow.addView(TextView(context).apply {
                    text = "📷 Today's Selfies • $todayStr"
                    setTextColor(Color.parseColor("#0F172A"))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
                    setTypeface(null, Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                hRow.addView(TextView(context).apply {
                    text = "✕"
                    setTextColor(Color.parseColor("#475569"))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17f)
                    setTypeface(null, Typeface.BOLD)
                    setPadding(dp(8), dp(2), dp(4), dp(2))
                    setOnClickListener { dlg.dismiss() }
                })
                root.addView(hRow)

                val scroll = ScrollView(context).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        (context.resources.displayMetrics.heightPixels * 0.68f).toInt()
                    ).apply { topMargin = dp(10) }
                }
                val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

                if (workers.isEmpty()) {
                    list.addView(TextView(context).apply {
                        text = "No workers found in this unit."
                        setTextColor(Color.parseColor("#64748B"))
                        setPadding(dp(8), dp(16), dp(8), dp(16))
                    })
                } else {
                    workers.forEach { (devId, wName) ->
                        val dayObj = allJson?.optJSONObject(devId)?.optJSONObject(todayStr)
                        val s1 = dayObj?.optJSONObject("s1")
                        val s2 = dayObj?.optJSONObject("s2")
                        val hasS1 = (s1?.optString("imgB64", "") ?: "").isNotBlank()
                        val hasS2 = (s2?.optString("imgB64", "") ?: "").isNotBlank()

                        val card = LinearLayout(context).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(10), dp(10), dp(10), dp(10))
                            background = GradientDrawable().apply {
                                setColor(Color.WHITE)
                                cornerRadius = dp(12).toFloat()
                                setStroke(dp(1), Color.parseColor(if (hasS1 || hasS2) "#93C5FD" else "#E2E8F0"))
                            }
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { bottomMargin = dp(9) }
                        }

                        val top = LinearLayout(context).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                        }
                        top.addView(TextView(context).apply {
                            text = wName
                            setTextColor(Color.parseColor("#0F172A"))
                            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                            setTypeface(null, Typeface.BOLD)
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        top.addView(TextView(context).apply {
                            text = if (hasS1 || hasS2) "⚙️ Full Control" else "📷 Request"
                            setTextColor(Color.WHITE)
                            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
                            setTypeface(null, Typeface.BOLD)
                            setPadding(dp(9), dp(5), dp(9), dp(5))
                            background = pill(if (hasS1 || hasS2) "#0B3D91" else "#7E22CE", 8)
                            setOnClickListener {
                                if (hasS1 || hasS2) {
                                    dlg.dismiss()
                                    onOpenWorkerPhotoControl(devId, wName, todayStr)
                                } else {
                                    sendMasterSelfieRequest(context, devId, todayStr, 1) { ok ->
                                        Toast.makeText(
                                            context,
                                            if (ok) "📷 Fresh Selfie request sent to $wName!" else "Network error",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                            }
                        })
                        card.addView(top)

                        if (hasS1 || hasS2) {
                            val thumbsRow = LinearLayout(context).apply {
                                orientation = LinearLayout.HORIZONTAL
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                                ).apply { topMargin = dp(8) }
                            }
                            listOf("S1" to s1, "S2" to s2).forEachIndexed { idx, (lbl, obj) ->
                                val b64 = obj?.optString("imgB64", "") ?: ""
                                val col = LinearLayout(context).apply {
                                    orientation = LinearLayout.VERTICAL
                                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                        if (idx > 0) leftMargin = dp(6)
                                    }
                                }
                                if (b64.isNotBlank()) {
                                    val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
                                    val bmp = if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size) else null
                                    if (bmp != null) {
                                        col.addView(ImageView(context).apply {
                                            setImageBitmap(bmp)
                                            scaleType = ImageView.ScaleType.CENTER_CROP
                                            layoutParams = LinearLayout.LayoutParams(
                                                ViewGroup.LayoutParams.MATCH_PARENT, dp(110)
                                            )
                                            setOnClickListener {
                                                showFullScreenSelfieZoom(context, bmp, "$wName • $todayStr • $lbl")
                                            }
                                        })
                                    }
                                    col.addView(TextView(context).apply {
                                        text = "$lbl • ${obj?.optString("distText", "LIVE") ?: "LIVE"}"
                                        setTextColor(Color.parseColor("#0B4F2C"))
                                        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9.5f)
                                        setTypeface(null, Typeface.BOLD)
                                    })
                                } else {
                                    col.addView(TextView(context).apply {
                                        text = "$lbl: Pending"
                                        gravity = Gravity.CENTER
                                        setTextColor(Color.parseColor("#94A3B8"))
                                        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
                                        setPadding(dp(6), dp(42), dp(6), dp(42))
                                        background = pill("#F1F5F9", 8)
                                    })
                                }
                                thumbsRow.addView(col)
                            }
                            card.addView(thumbsRow)
                        } else {
                            card.addView(TextView(context).apply {
                                text = "Aaj abhi tak koi selfie upload nahi hui"
                                setTextColor(Color.parseColor("#64748B"))
                                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                                ).apply { topMargin = dp(4) }
                            })
                        }
                        list.addView(card)
                    }
                }

                scroll.addView(list)
                root.addView(scroll)
                dlg.setContentView(root)
                dlg.window?.setLayout((context.resources.displayMetrics.widthPixels * 0.92f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
                dlg.show()
            }
        }
    }
}
