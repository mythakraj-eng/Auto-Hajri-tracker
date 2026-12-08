package com.autohajri.tracker

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.RawRes
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * V11.9 Professional Material-3 Permission Setup Sheet (100% Google Play Protect Clean):
 * - Clean white elevated card with 3-step segmented progress bar, real drawn radio-button
 *   preview card, full-width primary CTA button, and 1-tap mute toggle for Kore Hindi voice.
 * - Never opens devOptionsContainer (5-tap Worker rule stays 100% intact).
 */
object PermissionCoachDialog {

    private var activePlayer: MediaPlayer? = null
    private var activeDialog: Dialog? = null
    private var isMuted: Boolean = false

    data class SetupHealth(
        val fineLocation: Boolean,
        val backgroundLocation: Boolean,
        val batteryUnrestricted: Boolean
    ) {
        val allGreen: Boolean get() = fineLocation && backgroundLocation && batteryUnrestricted
        val missingStepNumber: Int
            get() = when {
                !fineLocation -> 1
                !backgroundLocation -> 2
                !batteryUnrestricted -> 3
                else -> 0
            }
        val missingCount: Int
            get() = (if (!fineLocation) 1 else 0) +
                (if (!backgroundLocation) 1 else 0) +
                (if (!batteryUnrestricted) 1 else 0)
    }

    fun inspectHealth(context: Context): SetupHealth {
        val fine = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val bg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            fine
        }
        val bat = OemBatteryHelper.isIgnoringBatteryOptimizations(context)
        return SetupHealth(fine, bg, bat)
    }

    fun stopVoice() {
        runCatching {
            activePlayer?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        }
        activePlayer = null
    }

    private fun playVoice(context: Context, @RawRes resId: Int) {
        stopVoice()
        if (isMuted) return
        val appCtx = context.applicationContext
        runCatching {
            val mp = MediaPlayer()
            val afd = appCtx.resources.openRawResourceFd(resId) ?: return
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            afd.close()
            mp.setVolume(1.0f, 1.0f)
            mp.setOnCompletionListener { stopVoice() }
            mp.prepare()
            activePlayer = mp
            mp.start()
        }
    }

    private fun roundedBg(fillHex: String, radiusPx: Float, strokeHex: String? = null, strokePx: Int = 0): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = radiusPx
            if (strokeHex != null && strokePx > 0) {
                setStroke(strokePx, Color.parseColor(strokeHex))
            }
        }
    }

    private fun circleDot(fillHex: String, sizePx: Int, strokeHex: String? = null, strokePx: Int = 0): View {
        return View(activeDialog?.context ?: return View(null)).apply {
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(fillHex))
                if (strokeHex != null && strokePx > 0) {
                    setStroke(strokePx, Color.parseColor(strokeHex))
                }
            }
        }
    }

    fun showNextStepIfNeeded(activity: Activity, forceShow: Boolean = false) {
        if (BuildConfig.IS_MASTER_APP || activity.isFinishing || activity.isDestroyed) return
        val health = inspectHealth(activity)
        val prefs = activity.getSharedPreferences("auto_hajri_v118_coach", Context.MODE_PRIVATE)

        if (health.allGreen) {
            if (!prefs.getBoolean("celebrated_done", false)) {
                prefs.edit().putBoolean("celebrated_done", true).apply()
                playVoice(activity, R.raw.v118_perm_done)
            }
            return
        }

        if (!forceShow) {
            val lastShownMs = prefs.getLong("last_auto_coach_ms", 0L)
            if (System.currentTimeMillis() - lastShownMs < 60_000L) return
            prefs.edit().putLong("last_auto_coach_ms", System.currentTimeMillis()).apply()
        }

        runCatching { activeDialog?.dismiss() }

        val step = health.missingStepNumber
        val d = activity.resources.displayMetrics.density
        val dp = { v: Int -> (v * d).toInt() }

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCancelable(true)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
        }
        activeDialog = dialog

        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(16))
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#FFFFFF", dp(24).toFloat(), "#E2E8F0", dp(1))
            elevation = dp(16).toFloat()
            setPadding(dp(22), dp(14), dp(22), dp(20))
        }

        // Subtle drag handle
        val handle = View(activity).apply {
            background = roundedBg("#CBD5E1", dp(4).toFloat())
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
        }
        card.addView(handle)

        // Top row: Step label + Mute toggle
        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val stepLabel = TextView(activity).apply {
            text = "SETUP  ·  STEP $step OF 3"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#059669"))
            letterSpacing = 0.08f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val muteBtn = TextView(activity).apply {
            text = if (isMuted) "Muted" else "Hindi Voice"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#475569"))
            background = roundedBg("#F1F5F9", dp(14).toFloat())
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener {
                isMuted = !isMuted
                text = if (isMuted) "Muted" else "Hindi Voice"
                if (isMuted) stopVoice()
            }
        }
        topRow.addView(stepLabel)
        topRow.addView(muteBtn)
        card.addView(topRow)

        // 3-Segment Progress Bar
        val progRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(5)
            ).apply { bottomMargin = dp(18) }
        }
        for (i in 1..3) {
            val seg = View(activity).apply {
                val color = if (i <= step) "#059669" else "#E2E8F0"
                background = roundedBg(color, dp(3).toFloat())
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (i < 3) marginEnd = dp(6)
                }
            }
            progRow.addView(seg)
        }
        card.addView(progRow)

        // Title & Subtitle
        val titleTv = TextView(activity).apply {
            text = when (step) {
                1 -> "Allow Location Access"
                2 -> "Select \"Allow all the time\""
                else -> "Keep Attendance Active"
            }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
        }
        card.addView(titleTv)

        val subtitleTv = TextView(activity).apply {
            text = when (step) {
                1 -> "ऑटो हाजिरी चालू करने के लिए अगली स्क्रीन पर 'While using the app' (Allow) दबाएं।"
                2 -> "ड्यूटी अपने आप लॉक होने के लिए अगली स्क्रीन पर सबसे ऊपर वाला विकल्प 'Allow all the time' चुनें।"
                else -> "फोन लॉक होने पर भी हाजिरी बंद न हो, इसके लिए अगली स्क्रीन पर 'Allow' दबाएं।"
            }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(Color.parseColor("#475569"))
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(6), 0, dp(16))
        }
        card.addView(subtitleTv)

        // Clean Visual Preview Box
        val previewBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#F8FAFC", dp(16).toFloat(), "#E2E8F0", dp(1))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(18) }
        }

        if (step == 2) {
            fun addRadioRow(label: String, selected: Boolean) {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    if (selected) {
                        background = roundedBg("#ECFDF5", dp(12).toFloat(), "#10B981", dp(2))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(4) }
                }
                val dot = View(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(10) }
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(if (selected) Color.parseColor("#059669") else Color.TRANSPARENT)
                        setStroke(dp(2), Color.parseColor(if (selected) "#059669" else "#94A3B8"))
                    }
                }
                val tv = TextView(activity).apply {
                    text = label
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, if (selected) 13.5f else 12.5f)
                    setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(Color.parseColor(if (selected) "#065F46" else "#94A3B8"))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                row.addView(dot)
                row.addView(tv)
                if (selected) {
                    row.addView(TextView(activity).apply {
                        text = "SELECT"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.WHITE)
                        background = roundedBg("#059669", dp(8).toFloat())
                        setPadding(dp(7), dp(3), dp(7), dp(3))
                    })
                }
                previewBox.addView(row)
            }
            addRadioRow("Allow all the time", true)
            addRadioRow("Allow only while using the app", false)
            addRadioRow("Don't allow", false)
        } else {
            fun addCheckItem(num: Int, title: String, done: Boolean, current: Boolean) {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    if (current) {
                        background = roundedBg("#ECFDF5", dp(10).toFloat(), "#10B981", dp(1))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(4) }
                }
                val badge = TextView(activity).apply {
                    text = if (done) "✓" else num.toString()
                    gravity = Gravity.CENTER
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(if (done || current) Color.WHITE else Color.parseColor("#64748B"))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor(when {
                            done -> "#059669"
                            current -> "#0F172A"
                            else -> "#E2E8F0"
                        }))
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(10) }
                }
                val tv = TextView(activity).apply {
                    text = title
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTypeface(null, if (current) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(Color.parseColor(if (done) "#059669" else if (current) "#0F172A" else "#64748B"))
                }
                row.addView(badge)
                row.addView(tv)
                previewBox.addView(row)
            }
            addCheckItem(1, "Location Access (Allow)", health.fineLocation, step == 1)
            addCheckItem(2, "Background Location (All the time)", health.backgroundLocation, step == 2)
            addCheckItem(3, "Unrestricted Battery (Allow)", health.batteryUnrestricted, step == 3)
        }
        card.addView(previewBox)

        // Primary Full-Width CTA Button
        val ctaLabel = when (step) {
            1 -> "Continue & Tap Allow  →"
            2 -> "Open Location Settings  →"
            else -> "Allow Unrestricted Battery  →"
        }
        val btnPrimary = TextView(activity).apply {
            text = ctaLabel
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundedBg("#059669", dp(14).toFloat())
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                stopVoice()
                dialog.dismiss()
                when (step) {
                    1 -> {
                        ActivityCompat.requestPermissions(
                            activity,
                            arrayOf(
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION
                            ),
                            911
                        )
                    }
                    2 -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            runCatching {
                                ActivityCompat.requestPermissions(
                                    activity,
                                    arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                                    912
                                )
                            }.onFailure { openAppDetails(activity) }
                        }
                    }
                    else -> {
                        runCatching {
                            activity.startActivity(OemBatteryHelper.buildBatteryWhitelistIntent(activity))
                        }
                    }
                }
            }
        }
        card.addView(btnPrimary)

        val btnLater = TextView(activity).apply {
            text = "Remind me later"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(Color.parseColor("#64748B"))
            setPadding(dp(12), dp(12), dp(12), dp(4))
            setOnClickListener {
                stopVoice()
                dialog.dismiss()
            }
        }
        card.addView(btnLater)

        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.setOnDismissListener { stopVoice() }

        val voiceRes = when (step) {
            1 -> R.raw.v118_perm_step1_loc
            2 -> R.raw.v118_perm_step2_bg
            else -> R.raw.v118_perm_step3_bat
        }
        playVoice(activity, voiceRes)
        dialog.show()
    }

    private fun openAppDetails(activity: Activity) {
        runCatching {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${activity.packageName}")
            }
            activity.startActivity(intent)
        }
    }
}
