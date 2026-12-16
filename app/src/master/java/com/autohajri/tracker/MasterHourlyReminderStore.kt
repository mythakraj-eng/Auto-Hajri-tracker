package com.autohajri.tracker

import android.content.Context
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * V11.17 Master-Only Hourly Duty Reminder Settings Store.
 * Full control over every reminder parameter: shift window, interval, minute offset,
 * factory geofence gating, week-off skip, default & per-hour custom content, full-screen
 * over-any-app overlay, Studio Human / Google Neural HD TTS / Custom Audio Voice,
 * voice picker, pitch, speed, chime, vibration, snooze, auto-dismiss, and custom voice commands.
 */
object MasterHourlyReminderStore {

    private const val PREFS = "master_hourly_reminder_prefs_v1"

    const val DEFAULT_MESSAGE_TEXT = "Hourly floor & machine round"

    const val SHIFT_AUTO = "AUTO"
    const val SHIFT_DAY_ONLY = "DAY_ONLY"
    const val SHIFT_NIGHT_ONLY = "NIGHT_ONLY"
    const val SHIFT_CUSTOM = "CUSTOM"
    const val SHIFT_ALL_DAY = "ALL_DAY"

    const val STYLE_FULL_SCREEN = "FULL_SCREEN"
    const val STYLE_VOICE_CHIME = "VOICE_CHIME"
    const val STYLE_CHIME_ONLY = "CHIME_ONLY"

    const val LANG_HI_IN = "HI_IN"
    const val LANG_EN_IN = "EN_IN"

    const val VOICE_STUDIO_HUMAN = "STUDIO_HUMAN"
    const val VOICE_NEURAL_TTS = "NEURAL_TTS"
    const val VOICE_CUSTOM_AUDIO = "CUSTOM_AUDIO"

    data class Config(
        val enabled: Boolean = false,
        val shiftMode: String = SHIFT_AUTO,
        val customStartHour: Int = 8,
        val customEndHour: Int = 20,
        val intervalMinutes: Int = 60,
        val minuteOffset: Int = 0,
        val onlyInsideFactory: Boolean = true,
        val skipWeekOff: Boolean = true,
        val defaultMessage: String = DEFAULT_MESSAGE_TEXT,
        val perHourMessages: Map<Int, String> = emptyMap(),
        val alertStyle: String = STYLE_FULL_SCREEN,
        val fullScreenOverApps: Boolean = true,
        val speakAloud: Boolean = true,
        val voiceSource: String = VOICE_STUDIO_HUMAN,
        val ttsLanguage: String = LANG_HI_IN,
        val ttsSpeechRate: Float = 0.96f,
        val ttsPitch: Float = 1.0f,
        val selectedVoiceName: String = "",
        val customAudioUri: String = "",
        val customAudioLabel: String = "",
        val playChime: Boolean = true,
        val vibrate: Boolean = true,
        val autoDismissSeconds: Int = 60,
        val snoozeMinutes: Int = 10,
        val voiceCommandsEnabled: Boolean = true,
        val dismissKeywords: String = "dismiss,done,stop,ok,ho gaya,band karo,theek hai",
        val snoozeKeywords: String = "snooze,later,baad mein,10 minute",
        val muteKeywords: String = "mute,quiet,chup,aaj band karo",
        val mutedUntilEpochMs: Long = 0L
    )

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(context: Context): Config {
        val p = prefs(context)
        val map = mutableMapOf<Int, String>()
        val rawJson = p.getString("per_hour_json", "").orEmpty()
        if (rawJson.isNotBlank()) {
            runCatching {
                val obj = JSONObject(rawJson)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val h = k.toIntOrNull()
                    val v = obj.optString(k, "").trim()
                    if (h != null && h in 0..23 && v.isNotBlank()) {
                        map[h] = v
                    }
                }
            }
        }
        return Config(
            enabled = p.getBoolean("enabled", false),
            shiftMode = p.getString("shift_mode", SHIFT_AUTO) ?: SHIFT_AUTO,
            customStartHour = p.getInt("custom_start_hour", 8).coerceIn(0, 23),
            customEndHour = p.getInt("custom_end_hour", 20).coerceIn(0, 23),
            intervalMinutes = p.getInt("interval_minutes", 60).coerceIn(15, 240),
            minuteOffset = p.getInt("minute_offset", 0).coerceIn(0, 55),
            onlyInsideFactory = p.getBoolean("only_inside_factory", true),
            skipWeekOff = p.getBoolean("skip_week_off", true),
            defaultMessage = p.getString("default_message", DEFAULT_MESSAGE_TEXT)
                ?.takeIf { it.isNotBlank() } ?: DEFAULT_MESSAGE_TEXT,
            perHourMessages = map,
            alertStyle = p.getString("alert_style", STYLE_FULL_SCREEN) ?: STYLE_FULL_SCREEN,
            fullScreenOverApps = p.getBoolean("full_screen_over_apps", true),
            speakAloud = p.getBoolean("speak_aloud", true),
            voiceSource = p.getString("voice_source", VOICE_STUDIO_HUMAN) ?: VOICE_STUDIO_HUMAN,
            ttsLanguage = p.getString("tts_language", LANG_HI_IN) ?: LANG_HI_IN,
            ttsSpeechRate = p.getFloat("tts_speech_rate", 0.96f).coerceIn(0.65f, 1.4f),
            ttsPitch = p.getFloat("tts_pitch", 1.0f).coerceIn(0.75f, 1.3f),
            selectedVoiceName = p.getString("selected_voice_name", "").orEmpty(),
            customAudioUri = p.getString("custom_audio_uri", "").orEmpty(),
            customAudioLabel = p.getString("custom_audio_label", "").orEmpty(),
            playChime = p.getBoolean("play_chime", true),
            vibrate = p.getBoolean("vibrate", true),
            autoDismissSeconds = p.getInt("auto_dismiss_seconds", 60).coerceIn(0, 300),
            snoozeMinutes = p.getInt("snooze_minutes", 10).coerceIn(1, 60),
            voiceCommandsEnabled = p.getBoolean("voice_commands_enabled", true),
            dismissKeywords = p.getString("dismiss_keywords", "dismiss,done,stop,ok,ho gaya,band karo,theek hai")
                ?: "dismiss,done,stop,ok,ho gaya,band karo,theek hai",
            snoozeKeywords = p.getString("snooze_keywords", "snooze,later,baad mein,10 minute")
                ?: "snooze,later,baad mein,10 minute",
            muteKeywords = p.getString("mute_keywords", "mute,quiet,chup,aaj band karo")
                ?: "mute,quiet,chup,aaj band karo",
            mutedUntilEpochMs = p.getLong("muted_until_epoch_ms", 0L)
        )
    }

    fun save(context: Context, cfg: Config) {
        val json = JSONObject()
        for ((h, msg) in cfg.perHourMessages) {
            if (h in 0..23 && msg.isNotBlank()) {
                json.put(h.toString(), msg.trim())
            }
        }
        prefs(context).edit()
            .putBoolean("enabled", cfg.enabled)
            .putString("shift_mode", cfg.shiftMode)
            .putInt("custom_start_hour", cfg.customStartHour.coerceIn(0, 23))
            .putInt("custom_end_hour", cfg.customEndHour.coerceIn(0, 23))
            .putInt("interval_minutes", cfg.intervalMinutes.coerceIn(15, 240))
            .putInt("minute_offset", cfg.minuteOffset.coerceIn(0, 55))
            .putBoolean("only_inside_factory", cfg.onlyInsideFactory)
            .putBoolean("skip_week_off", cfg.skipWeekOff)
            .putString("default_message", cfg.defaultMessage.trim().ifBlank { DEFAULT_MESSAGE_TEXT })
            .putString("per_hour_json", json.toString())
            .putString("alert_style", cfg.alertStyle)
            .putBoolean("full_screen_over_apps", cfg.fullScreenOverApps)
            .putBoolean("speak_aloud", cfg.speakAloud)
            .putString("voice_source", cfg.voiceSource)
            .putString("tts_language", cfg.ttsLanguage)
            .putFloat("tts_speech_rate", cfg.ttsSpeechRate.coerceIn(0.65f, 1.4f))
            .putFloat("tts_pitch", cfg.ttsPitch.coerceIn(0.75f, 1.3f))
            .putString("selected_voice_name", cfg.selectedVoiceName.trim())
            .putString("custom_audio_uri", cfg.customAudioUri.trim())
            .putString("custom_audio_label", cfg.customAudioLabel.trim())
            .putBoolean("play_chime", cfg.playChime)
            .putBoolean("vibrate", cfg.vibrate)
            .putInt("auto_dismiss_seconds", cfg.autoDismissSeconds.coerceIn(0, 300))
            .putInt("snooze_minutes", cfg.snoozeMinutes.coerceIn(1, 60))
            .putBoolean("voice_commands_enabled", cfg.voiceCommandsEnabled)
            .putString("dismiss_keywords", cfg.dismissKeywords.trim())
            .putString("snooze_keywords", cfg.snoozeKeywords.trim())
            .putString("mute_keywords", cfg.muteKeywords.trim())
            .putLong("muted_until_epoch_ms", cfg.mutedUntilEpochMs)
            .apply()
    }

    fun update(context: Context, transform: (Config) -> Config): Config {
        val updated = transform(load(context))
        save(context, updated)
        return updated
    }

    fun resetToDefaults(context: Context): Config {
        val def = Config(enabled = load(context).enabled)
        save(context, def)
        return def
    }

    fun isMutedNow(cfg: Config, nowMs: Long = System.currentTimeMillis()): Boolean =
        cfg.mutedUntilEpochMs > nowMs

    fun muteForRestOfShift(context: Context, now: Calendar = Calendar.getInstance()): Long {
        val (shift, _) = ShiftPolicy.resolve(now)
        val endCal = (now.clone() as Calendar).apply {
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (shift == "DAY") {
                set(Calendar.HOUR_OF_DAY, 20)
                if (timeInMillis <= now.timeInMillis) add(Calendar.DAY_OF_MONTH, 1)
            } else {
                set(Calendar.HOUR_OF_DAY, 8)
                if (timeInMillis <= now.timeInMillis) add(Calendar.DAY_OF_MONTH, 1)
            }
        }
        update(context) { it.copy(mutedUntilEpochMs = endCal.timeInMillis) }
        return endCal.timeInMillis
    }

    fun clearMute(context: Context) {
        update(context) { it.copy(mutedUntilEpochMs = 0L) }
    }

    fun resolveMessageForHour(cfg: Config, hour24: Int): String {
        val custom = cfg.perHourMessages[hour24.coerceIn(0, 23)]?.trim()
        return if (!custom.isNullOrBlank()) custom else cfg.defaultMessage
    }

    fun isHourWithinShiftWindow(cfg: Config, hour24: Int): Boolean {
        val h = hour24.coerceIn(0, 23)
        return when (cfg.shiftMode) {
            SHIFT_ALL_DAY -> true
            SHIFT_AUTO -> true
            SHIFT_DAY_ONLY -> h in 8..19
            SHIFT_NIGHT_ONLY -> h >= 20 || h < 8
            SHIFT_CUSTOM -> {
                val start = cfg.customStartHour
                val end = cfg.customEndHour
                if (start == end) true
                else if (start < end) h in start until end
                else (h >= start || h < end)
            }
            else -> true
        }
    }

    fun shiftBannerLabel(cfg: Config, now: Calendar = Calendar.getInstance()): String {
        return when (cfg.shiftMode) {
            SHIFT_DAY_ONLY -> "Day Shift (08:00 AM – 08:00 PM)"
            SHIFT_NIGHT_ONLY -> "Night Shift (08:00 PM – 08:00 AM)"
            SHIFT_CUSTOM -> "Custom (${formatHour12(cfg.customStartHour)} – ${formatHour12(cfg.customEndHour)})"
            SHIFT_ALL_DAY -> "All Day (24×7)"
            else -> {
                val (shift, _) = ShiftPolicy.resolve(now)
                if (shift == "DAY") "Auto Shift: Day (08:00 AM – 08:00 PM)"
                else "Auto Shift: Night (08:00 PM – 08:00 AM)"
            }
        }
    }

    fun computeShiftHourProgress(now: Calendar = Calendar.getInstance()): String {
        val (shift, _) = ShiftPolicy.resolve(now)
        val h = now.get(Calendar.HOUR_OF_DAY)
        val hourIndex = if (shift == "DAY") {
            ((h - 8).coerceAtLeast(0) + 1).coerceIn(1, 12)
        } else {
            val offset = if (h >= 20) h - 20 else h + 4
            (offset + 1).coerceIn(1, 12)
        }
        return "Hour $hourIndex of 12"
    }

    fun nextTriggerEpochMs(cfg: Config, now: Calendar = Calendar.getInstance()): Long {
        val step = cfg.intervalMinutes.coerceIn(15, 240)
        val base = (now.clone() as Calendar).apply {
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val probe = (base.clone() as Calendar).apply { add(Calendar.MINUTE, 1) }
        val maxSteps = 48 * 60
        for (i in 0 until maxSteps) {
            val h = probe.get(Calendar.HOUR_OF_DAY)
            val m = probe.get(Calendar.MINUTE)
            val totalMinsFromMidnight = h * 60 + m
            val aligned = if (step == 60) {
                m == (cfg.minuteOffset % 60)
            } else {
                val shifted = (totalMinsFromMidnight - (cfg.minuteOffset % step) + 1440) % step
                shifted == 0
            }
            if (aligned && isHourWithinShiftWindow(cfg, h)) {
                return probe.timeInMillis
            }
            probe.add(Calendar.MINUTE, 1)
        }
        return now.timeInMillis + step * 60_000L
    }

    fun formatHour12(hour24: Int): String {
        val h = hour24.coerceIn(0, 23)
        val amPm = if (h < 12) "AM" else "PM"
        val h12 = when {
            h == 0 -> 12
            h > 12 -> h - 12
            else -> h
        }
        return String.format(Locale.US, "%02d:00 %s", h12, amPm)
    }

    fun formatTimeShort(epochMs: Long): String =
        SimpleDateFormat("hh:mm a", Locale.US).format(Date(epochMs))

    fun parseKeywords(csv: String): List<String> =
        csv.split(",", ";", "\n")
            .map { it.trim().lowercase(Locale.US) }
            .filter { it.isNotBlank() }
}
