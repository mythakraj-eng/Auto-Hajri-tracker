package com.autohajri.tracker

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * V11.24 Two-Times Machine Selfie Proof Manager:
 * - Captures 2 timestamped selfies with machine per shift:
 *     Slot 1: Shift IN (With Machine)
 *     Slot 2: Shift OUT (With Machine)
 * - Burns a clean printed timestamp strip onto each JPEG, stores locally in filesDir/machine_selfies,
 *   and syncs lightweight thumbnail + timestamp to Firebase RTDB (100% on-demand, zero background service).
 * - Displays the floating Selfie Proof Window when a selected date row is tapped a second time.
 */
object MachineSelfieManager {

    private const val PREF_NAME = "machine_selfie_proofs_v1"
    private const val RTDB_BASE = "https://auto-hajri-default-rtdb.firebaseio.com"
    private val ioExec = Executors.newSingleThreadExecutor()

    data class SelfieEntry(
        val slot: Int,
        val dateStr: String,
        val timestampText: String,
        val capturedAtMs: Long,
        val localFile: File?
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

    /**
     * Processes raw camera photo, burns crisp printed timestamp strip, saves compressed JPEG,
     * updates AttendanceStore (marks P when both selfies exist), and uploads lightweight proof to Firebase.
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
                val slotLabel = if (slot == 1) "SELFIE 1 (IN • MACHINE)" else "SELFIE 2 (OUT • MACHINE)"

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
                    put("tsMs", nowMs)
                    put("slot", slot)
                }
                context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .edit().putString("${dateStr}_s$slot", meta.toString()).apply()

                // Auto-mark Hajri in AttendanceStore when both machine selfies are captured
                val totalForDay = countSelfiesForDate(context, dateStr)
                val timeShort = SimpleDateFormat("hh:mm a", Locale.US).format(Date(nowMs))
                val existing = store.getRecord(dateStr)
                val inTime = if (slot == 1) timeShort else (existing?.inTime?.ifBlank { timeShort } ?: timeShort)
                val outTime = if (slot == 2) timeShort else (existing?.outTime ?: "")
                val newStatus = if (totalForDay >= 2) "PRESENT" else (existing?.status?.takeIf { it == "PRESENT" || it == "DOUBLE" } ?: "PRESENT")
                store.saveRecord(
                    HajriRecord(
                        date = dateStr,
                        status = newStatus,
                        shiftType = existing?.shiftType?.ifBlank { "DAY" } ?: "DAY",
                        inTime = inTime,
                        outTime = outTime,
                        totalMinutes = if (totalForDay >= 2) 720 else (existing?.totalMinutes ?: 0),
                        note = if (totalForDay >= 2) "2x Machine Selfie Verified" else "Selfie 1/2 Captured"
                    )
                )

                // Upload lightweight proof to Firebase RTDB (best-effort)
                uploadSelfieToFirebase(context, dateStr, slot, tsText, nowMs, b64)

                SelfieEntry(slot, dateStr, tsText, nowMs, finalFile)
            }.getOrNull()

            android.os.Handler(android.os.Looper.getMainLooper()).post {
                onComplete(result)
            }
        }
    }

    private fun burnTimestampStrip(src: Bitmap, label: String, tsText: String): Bitmap {
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(out)
        val w = out.width.toFloat()
        val h = out.height.toFloat()
        val barH = (h * 0.11f).coerceIn(54f, 110f)

        val bgPaint = Paint().apply { color = Color.argb(190, 18, 12, 22) }
        c.drawRect(0f, h - barH, w, h, bgPaint)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = (barH * 0.30f).coerceIn(18f, 32f)
        }
        c.drawText(label, w * 0.03f, h - barH * 0.56f, textPaint)

        textPaint.color = Color.parseColor("#F5C2F2")
        textPaint.textSize = (barH * 0.28f).coerceIn(16f, 28f)
        c.drawText(tsText, w * 0.03f, h - barH * 0.18f, textPaint)
        return out
    }

    private fun uploadSelfieToFirebase(context: Context, dateStr: String, slot: Int, tsText: String, tsMs: Long, b64: String) {
        runCatching {
            val workerId = FirebaseSyncManager.get(context).getLocalProfile().workerId.ifBlank { return }
            val url = URL("$RTDB_BASE/machine_selfies/$workerId/$dateStr/s$slot.json")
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
                put("tsMs", tsMs)
                put("imgB64", b64)
            }.toString()
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            conn.responseCode
            conn.disconnect()
        }
    }

    /**
     * Opens the clean floating Selfie Proof Window when a selected date row is tapped a 2nd time.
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
        val titleTv = TextView(context).apply {
            text = "Machine Selfies • $dateStr"
            setTextColor(Color.parseColor("#18111E"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeTv = TextView(context).apply {
            text = "✕"
            setTextColor(Color.parseColor("#5B2A59"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), dp(2), dp(4), dp(2))
            setOnClickListener { dialog.dismiss() }
        }
        headerRow.addView(titleTv)
        headerRow.addView(closeTv)
        root.addView(headerRow)

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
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
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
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
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            dp(185)
                        ).apply { topMargin = dp(8) }
                    })
                }
                card.addView(TextView(context).apply {
                    text = "🕒 ${entry.timestampText}"
                    setTextColor(Color.parseColor("#0B4F2C"))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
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
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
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
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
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
        dialog.window?.setLayout(
            (context.resources.displayMetrics.widthPixels * 0.88f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.show()
    }
}
