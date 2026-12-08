package com.autohajri.tracker

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.RawRes
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * V11.8 Visual Finger-Pointing + Kore Hindi Voice Permission Coach (100% Google Play Protect Clean):
 * - Runs ONLY when a required permission (Location, Background Location, or Unrestricted Battery) is missing.
 * - Shows a clear visual mockup with a green finger pointing at the exact option to tap + plays Kore Hindi voice.
 * - Uses native 1-tap ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS ("Allow") for Battery Unrestricted.
 * - Never touches or opens devOptionsContainer (5-tap Worker rule stays 100% intact).
 */
object PermissionCoachDialog {

    private var activePlayer: MediaPlayer? = null
    private var activeDialog: AlertDialog? = null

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

        // Don't spam on every resume unless forced by the red bottom pill
        if (!forceShow) {
            val lastShownMs = prefs.getLong("last_auto_coach_ms", 0L)
            if (System.currentTimeMillis() - lastShownMs < 15_000L) return
            prefs.edit().putLong("last_auto_coach_ms", System.currentTimeMillis()).apply()
        }

        runCatching { activeDialog?.dismiss() }

        val step = health.missingStepNumber
        val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(14))
            setBackgroundColor(Color.parseColor("#0F172A"))
        }

        val stepBadge = TextView(activity).apply {
            text = "🔊 हिंदी गाइड · स्टेप $step / 3"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#34D399"))
        }
        root.addView(stepBadge)

        val titleTv = TextView(activity).apply {
            text = when (step) {
                1 -> "लोकेशन चालू करें (Allow दबाएं)"
                2 -> "'Allow all the time' चुनें"
                else -> "बैटरी चालू रखें (Allow दबाएं)"
            }
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, dp(6), 0, dp(8))
        }
        root.addView(titleTv)

        val descTv = TextView(activity).apply {
            text = when (step) {
                1 -> "अगली स्क्रीन पर सबसे ऊपर वाला 'While using the app / Allow' बटन दबाएं।"
                2 -> "अगली स्क्रीन पर सबसे ऊपर वाला गोला 'Allow all the time' (हमेशा अनुमति दें) चुनें और बैक दबाएं।"
                else -> "फोन लॉक होने पर भी आपकी हाजिरी लगती रहे, इसके लिए अगली स्क्रीन पर 'Allow' दबाएं।"
            }
            textSize = 13.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(descTv)

        // Visual Finger-Pointing Mockup Card
        val mockup = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(2), Color.parseColor("#10B981"))
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        if (step == 2) {
            mockup.addView(TextView(activity).apply {
                text = "🟢  (●)  Allow all the time  👈  यहाँ दबाएं!"
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#34D399"))
                setPadding(0, dp(4), 0, dp(6))
            })
            mockup.addView(TextView(activity).apply {
                text = "❌  (○)  Allow only while using the app"
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, dp(2), 0, dp(2))
            })
            mockup.addView(TextView(activity).apply {
                text = "❌  (○)  Don't allow"
                textSize = 12f
                setTextColor(Color.parseColor("#64748B"))
                setPadding(0, dp(2), 0, dp(2))
            })
        } else {
            val targetLabel = if (step == 1) "While using the app / Allow" else "Allow / अनुमति दें"
            mockup.addView(TextView(activity).apply {
                text = "👆  [  $targetLabel  ]"
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#34D399"))
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(6))
            })
        }
        root.addView(mockup)

        val voiceRes = when (step) {
            1 -> R.raw.v118_perm_step1_loc
            2 -> R.raw.v118_perm_step2_bg
            else -> R.raw.v118_perm_step3_bat
        }
        playVoice(activity, voiceRes)

        val positiveText = when (step) {
            1 -> "आगे बढ़ें (Allow)"
            2 -> "सेटिंग खोलें ➔"
            else -> "Allow दबाएं ➔"
        }

        val dlg = AlertDialog.Builder(activity)
            .setView(root)
            .setCancelable(true)
            .setPositiveButton(positiveText) { _, _ ->
                stopVoice()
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
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            runCatching {
                                ActivityCompat.requestPermissions(
                                    activity,
                                    arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                                    912
                                )
                            }.onFailure {
                                openAppDetails(activity)
                            }
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            ActivityCompat.requestPermissions(
                                activity,
                                arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                                912
                            )
                        }
                    }
                    else -> {
                        runCatching {
                            activity.startActivity(OemBatteryHelper.buildBatteryWhitelistIntent(activity))
                        }
                    }
                }
            }
            .setNegativeButton("बाद में") { _, _ -> stopVoice() }
            .create()

        dlg.setOnDismissListener { stopVoice() }
        activeDialog = dlg
        dlg.show()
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
