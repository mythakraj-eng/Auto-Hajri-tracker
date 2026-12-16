package com.autohajri.tracker

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * V11.17 Master-Only Full-Screen Hourly Duty Reminder Overlay Activity.
 * Uses MasterReminderVoiceEngine for zero-overlap Studio Human / Google Neural HD / Custom Audio
 * speech playback, followed smoothly by hands-free Custom Voice Command listening.
 */
class MasterHourlyReminderActivity : AppCompatActivity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var cfg: MasterHourlyReminderStore.Config
    private var voiceEngine: MasterReminderVoiceEngine? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var vibrator: Vibrator? = null
    private var isClosing = false
    private var tvVoiceStatus: TextView? = null
    private var tvAutoDismiss: TextView? = null
    private var remainingAutoDismissSec = 0

    private val autoDismissTick = object : Runnable {
        override fun run() {
            if (isClosing || isFinishing || isDestroyed) return
            if (remainingAutoDismissSec <= 0) {
                dismissAndClose("Auto-dismissed")
                return
            }
            tvAutoDismiss?.text = "Auto-dismiss in ${remainingAutoDismissSec}s"
            remainingAutoDismissSec -= 1
            mainHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureLockScreenAndWake()

        cfg = MasterHourlyReminderStore.load(this)
        val isTest = intent.getBooleanExtra(MasterHourlyReminderScheduler.EXTRA_IS_TEST, false)
        val message = intent.getStringExtra(MasterHourlyReminderScheduler.EXTRA_MESSAGE)
            ?.takeIf { it.isNotBlank() } ?: cfg.defaultMessage
        val shiftBadge = intent.getStringExtra(MasterHourlyReminderScheduler.EXTRA_SHIFT_BADGE)
            ?.takeIf { it.isNotBlank() } ?: "ACTIVE SHIFT · AUTO HAJRI"
        val progressLine = intent.getStringExtra(MasterHourlyReminderScheduler.EXTRA_PROGRESS_LINE)
            ?.takeIf { it.isNotBlank() } ?: "Hourly Duty Reminder"
        val companyName = intent.getStringExtra(MasterHourlyReminderScheduler.EXTRA_COMPANY_NAME)
            ?.takeIf { it.isNotBlank() } ?: "Saboo Silk Mills"

        setContentView(buildFullScreenUi(message, shiftBadge, progressLine, companyName, isTest))

        startAudioAndVibration(message)

        if (cfg.autoDismissSeconds > 0) {
            remainingAutoDismissSec = cfg.autoDismissSeconds
            mainHandler.post(autoDismissTick)
        }
    }

    private fun configureLockScreenAndWake() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            runCatching { km?.requestDismissKeyguard(this, null) }
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.parseColor("#0B1120")
        window.navigationBarColor = Color.parseColor("#0B1120")
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun pill(fillHex: String, radiusDp: Int, strokeHex: String? = null, strokeDp: Int = 1): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeHex != null) setStroke(dp(strokeDp), Color.parseColor(strokeHex))
        }
    }

    private fun buildFullScreenUi(
        message: String,
        shiftBadge: String,
        progressLine: String,
        companyName: String,
        isTest: Boolean
    ): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(36), dp(24), dp(28))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(
                    Color.parseColor("#0B1120"),
                    Color.parseColor("#111B33"),
                    Color.parseColor("#1C1A12")
                )
            )
        }

        root.addView(TextView(this).apply {
            text = "👑  AUTO HAJRI MASTER"
            setTextColor(Color.parseColor("#EAB308"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            setTypeface(null, Typeface.BOLD)
            letterSpacing = 0.08f
            gravity = Gravity.CENTER
        })

        root.addView(TextView(this).apply {
            text = shiftBadge
            setTextColor(Color.parseColor("#FDE68A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = pill("#1E293B", 20, "#CA8A04", 1)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(10), 0, dp(26)) }
        })

        val timeNow = SimpleDateFormat("hh:mm a", Locale.US).format(Date())
        root.addView(TextView(this).apply {
            text = timeNow
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 48f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
        })

        root.addView(TextView(this).apply {
            text = progressLine
            setTextColor(Color.parseColor("#FACC15"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(24))
        })

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(22), dp(20), dp(22))
            background = pill("#1E293B", 22, "#475569", 1)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        card.addView(TextView(this).apply {
            text = "🔔"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 32f)
            gravity = Gravity.CENTER
        })

        card.addView(TextView(this).apply {
            text = message
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 19f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(8))
        })

        val voiceLabel = when (cfg.voiceSource) {
            MasterHourlyReminderStore.VOICE_CUSTOM_AUDIO -> "Custom Voice"
            MasterHourlyReminderStore.VOICE_NEURAL_TTS -> "Neural HD Voice"
            else -> "Studio Human Voice"
        }
        val audioSummary = buildList {
            if (cfg.speakAloud) add(voiceLabel)
            if (cfg.playChime) add("Chime")
            if (cfg.vibrate) add("Vibrate")
        }.joinToString(" + ").ifBlank { "Silent Visual" }

        card.addView(TextView(this).apply {
            text = "$audioSummary  ·  $companyName"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            gravity = Gravity.CENTER
        })

        val voiceTv = TextView(this).apply {
            val hasMic = ContextCompat.checkSelfPermission(
                this@MasterHourlyReminderActivity,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            text = when {
                !cfg.voiceCommandsEnabled -> "🎤 Voice commands OFF"
                !hasMic -> "🎤 Mic permission needed for voice commands"
                else -> "🔊 Speaking smoothly… voice listener ready next"
            }
            setTextColor(if (cfg.voiceCommandsEnabled && hasMic) Color.parseColor("#34D399") else Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = pill("#0F172A", 14, "#334155", 1)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(14), 0, 0) }
            setOnClickListener {
                if (cfg.voiceCommandsEnabled) startVoiceCommandListener()
            }
        }
        tvVoiceStatus = voiceTv
        card.addView(voiceTv)
        root.addView(card)

        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        })

        root.addView(TextView(this).apply {
            text = "✓  Dismiss"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = pill("#EAB308", 28)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(12)) }
            setOnClickListener { dismissAndClose("Reminder dismissed") }
        })

        root.addView(TextView(this).apply {
            text = "⏰  Snooze ${cfg.snoozeMinutes} min"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(18), dp(15), dp(18), dp(15))
            background = pill("#1E293B", 28, "#CA8A04", 2)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(14)) }
            setOnClickListener { snoozeAndClose() }
        })

        root.addView(TextView(this).apply {
            text = if (isTest) "Close Test Preview" else "Mute for rest of shift"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener {
                if (isTest) dismissAndClose("Test preview closed")
                else muteShiftAndClose()
            }
        })

        val autoTv = TextView(this).apply {
            text = if (cfg.autoDismissSeconds > 0) "Auto-dismiss in ${cfg.autoDismissSeconds}s" else ""
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            gravity = Gravity.CENTER
        }
        tvAutoDismiss = autoTv
        root.addView(autoTv)

        return root
    }

    private fun startAudioAndVibration(message: String) {
        if (cfg.vibrate) {
            runCatching {
                vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                    vm?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                }
                val pattern = longArrayOf(0L, 320L, 200L, 320L)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator?.vibrate(VibrationEffect.createWaveform(pattern, -1))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator?.vibrate(pattern, -1)
                }
            }
        }

        voiceEngine?.release()
        voiceEngine = MasterReminderVoiceEngine(this).also { engine ->
            engine.playAlertSequence(message, cfg) {
                if (!isClosing) {
                    startVoiceCommandListener()
                }
            }
        }
    }

    private fun startVoiceCommandListener() {
        if (isClosing || !cfg.voiceCommandsEnabled) return
        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            tvVoiceStatus?.text = "🎤 Grant Mic permission in Reminder Settings"
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            tvVoiceStatus?.text = "🎤 Speech recognizer unavailable on device"
            return
        }

        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                tvVoiceStatus?.text = "🎤 Listening… say Dismiss / Snooze / Mute"
                tvVoiceStatus?.setTextColor(Color.parseColor("#34D399"))
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) {
                if (isClosing) return
                tvVoiceStatus?.text = "🎤 Tap to listen again"
                tvVoiceStatus?.setTextColor(Color.parseColor("#FBBF24"))
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    mainHandler.postDelayed({ if (!isClosing) startVoiceCommandListener() }, 1200L)
                }
            }
            override fun onResults(results: Bundle?) {
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                handleVoiceTranscripts(matches)
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                handleVoiceTranscripts(matches)
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val langTag = if (cfg.ttsLanguage == MasterHourlyReminderStore.LANG_EN_IN) "en-IN" else "hi-IN"
        val recIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 4)
        }
        runCatching { speechRecognizer?.startListening(recIntent) }
    }

    private fun handleVoiceTranscripts(matches: List<String>) {
        if (isClosing || matches.isEmpty()) return
        val dismissWords = MasterHourlyReminderStore.parseKeywords(cfg.dismissKeywords)
        val snoozeWords = MasterHourlyReminderStore.parseKeywords(cfg.snoozeKeywords)
        val muteWords = MasterHourlyReminderStore.parseKeywords(cfg.muteKeywords)

        for (raw in matches) {
            val spoken = raw.lowercase(Locale.US)
            if (dismissWords.any { spoken.contains(it) }) {
                dismissAndClose("Voice command: \"$raw\"")
                return
            }
            if (snoozeWords.any { spoken.contains(it) }) {
                snoozeAndClose("Voice snooze: \"$raw\"")
                return
            }
            if (muteWords.any { spoken.contains(it) }) {
                muteShiftAndClose("Voice mute: \"$raw\"")
                return
            }
        }
        tvVoiceStatus?.text = "🎤 Heard \"${matches.first()}\" · Tap to retry"
    }

    private fun dismissAndClose(toastMsg: String) {
        if (isClosing) return
        isClosing = true
        MasterHourlyReminderScheduler.cancelNotification(this)
        Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun snoozeAndClose(toastMsg: String? = null) {
        if (isClosing) return
        isClosing = true
        MasterHourlyReminderScheduler.cancelNotification(this)
        MasterHourlyReminderScheduler.scheduleSnooze(this, cfg.snoozeMinutes)
        Toast.makeText(this, toastMsg ?: "Snoozed for ${cfg.snoozeMinutes} min", Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun muteShiftAndClose(toastMsg: String? = null) {
        if (isClosing) return
        isClosing = true
        MasterHourlyReminderScheduler.cancelNotification(this)
        val untilMs = MasterHourlyReminderStore.muteForRestOfShift(this)
        val untilStr = MasterHourlyReminderStore.formatTimeShort(untilMs)
        Toast.makeText(this, toastMsg ?: "Muted until $untilStr", Toast.LENGTH_SHORT).show()
        finish()
    }

    override fun onDestroy() {
        isClosing = true
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { voiceEngine?.release() }
        voiceEngine = null
        runCatching { vibrator?.cancel() }
        runCatching { speechRecognizer?.stopListening(); speechRecognizer?.destroy() }
        super.onDestroy()
    }
}
