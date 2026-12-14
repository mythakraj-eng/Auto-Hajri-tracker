package com.autohajri.tracker

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import androidx.core.app.NotificationCompat
import java.util.Calendar
import java.util.Locale

/**
 * V11.16 Master-Only Hourly Duty Reminder Scheduler & Trigger Dispatcher.
 * Schedules exact top-of-hour pulses via AlarmManager.setAlarmClock (Play-Protect safe,
 * no SCHEDULE_EXACT_ALARM needed) and dispatches Full-Screen Over-Any-App overlays,
 * Lock-Screen Full-Screen Intents, or High-Priority Voice/Chime banners.
 */
object MasterHourlyReminderScheduler {

    const val CHANNEL_ID = "master_hourly_duty_reminder_v1"
    const val NOTIFICATION_ID = 9416
    private const val REQ_HOURLY = 9401
    private const val REQ_SNOOZE = 9402

    const val ACTION_HOURLY_FIRE = "com.autohajri.tracker.MASTER_HOURLY_REMINDER_FIRE"
    const val ACTION_SNOOZE_FIRE = "com.autohajri.tracker.MASTER_HOURLY_REMINDER_SNOOZE_FIRE"
    const val ACTION_DISMISS = "com.autohajri.tracker.MASTER_HOURLY_REMINDER_DISMISS"
    const val ACTION_SNOOZE_NOW = "com.autohajri.tracker.MASTER_HOURLY_REMINDER_SNOOZE_NOW"
    const val ACTION_MUTE_SHIFT = "com.autohajri.tracker.MASTER_HOURLY_REMINDER_MUTE_SHIFT"

    const val EXTRA_IS_TEST = "extra_is_test"
    const val EXTRA_MESSAGE = "extra_message"
    const val EXTRA_SHIFT_BADGE = "extra_shift_badge"
    const val EXTRA_PROGRESS_LINE = "extra_progress_line"
    const val EXTRA_COMPANY_NAME = "extra_company_name"

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Master Hourly Duty Reminders",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Shift-aware hourly duty reminders & full-screen alarms for Auto Hajri Master"
            enableVibration(true)
            vibrationPattern = longArrayOf(0L, 350L, 200L, 350L)
            lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
            setSound(soundUri, audioAttrs)
        }
        nm.createNotificationChannel(ch)
    }

    fun syncSchedule(context: Context) {
        val app = context.applicationContext
        val cfg = MasterHourlyReminderStore.load(app)
        if (!cfg.enabled) {
            cancelAll(app)
            return
        }
        ensureChannel(app)
        val nextMs = MasterHourlyReminderStore.nextTriggerEpochMs(cfg)
        scheduleAlarmAt(app, nextMs, ACTION_HOURLY_FIRE, REQ_HOURLY)
    }

    fun scheduleSnooze(context: Context, minutes: Int? = null) {
        val app = context.applicationContext
        val cfg = MasterHourlyReminderStore.load(app)
        val mins = (minutes ?: cfg.snoozeMinutes).coerceIn(1, 60)
        val triggerMs = System.currentTimeMillis() + mins * 60_000L
        scheduleAlarmAt(app, triggerMs, ACTION_SNOOZE_FIRE, REQ_SNOOZE)
    }

    fun cancelAll(context: Context) {
        val app = context.applicationContext
        val am = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        listOf(ACTION_HOURLY_FIRE to REQ_HOURLY, ACTION_SNOOZE_FIRE to REQ_SNOOZE).forEach { (act, req) ->
            val pi = broadcastPi(app, act, req)
            runCatching { am.cancel(pi) }
        }
        cancelNotification(app)
    }

    fun cancelNotification(context: Context) {
        val nm = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        runCatching { nm?.cancel(NOTIFICATION_ID) }
    }

    private fun scheduleAlarmAt(context: Context, triggerAtMs: Long, action: String, reqCode: Int) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = broadcastPi(context, action, reqCode)
        val showIntent = PendingIntent.getActivity(
            context,
            reqCode + 100,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            piFlags()
        )
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                val info = AlarmManager.AlarmClockInfo(triggerAtMs, showIntent)
                am.setAlarmClock(info, pi)
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            }
        } catch (_: Exception) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
                } else {
                    am.set(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun broadcastPi(context: Context, action: String, reqCode: Int): PendingIntent {
        val intent = Intent(context, MasterHourlyReminderReceiver::class.java).apply {
            this.action = action
        }
        return PendingIntent.getBroadcast(context, reqCode, intent, piFlags())
    }

    private fun piFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }

    fun handleTrigger(context: Context, isTest: Boolean = false, isSnooze: Boolean = false) {
        val app = context.applicationContext
        val cfg = MasterHourlyReminderStore.load(app)
        if (!isTest && !cfg.enabled) return

        val now = Calendar.getInstance()
        val store = AttendanceStore(app)
        val dutyCfg = store.getConfig()
        val (_, insideFactory, _) = store.getLastRadarSummary()
        val (activeShift, _) = ShiftPolicy.resolve(now)

        if (!isTest && !isSnooze) {
            if (MasterHourlyReminderStore.isMutedNow(cfg)) return
            if (cfg.skipWeekOff && dutyCfg.weekOffDay in 1..7 &&
                now.get(Calendar.DAY_OF_WEEK) == dutyCfg.weekOffDay
            ) {
                return
            }
            if (!MasterHourlyReminderStore.isHourWithinShiftWindow(cfg, now.get(Calendar.HOUR_OF_DAY))) {
                return
            }
            if (cfg.onlyInsideFactory && dutyCfg.isSet && !insideFactory) {
                return
            }
        }

        ensureChannel(app)
        val hour24 = now.get(Calendar.HOUR_OF_DAY)
        val message = MasterHourlyReminderStore.resolveMessageForHour(cfg, hour24)
        val shiftBadge = when {
            isTest -> "$activeShift SHIFT · TEST PREVIEW"
            insideFactory -> "$activeShift SHIFT · INSIDE FACTORY"
            else -> "$activeShift SHIFT · DUTY WINDOW"
        }
        val progressLine = "Hourly Duty Reminder · ${MasterHourlyReminderStore.computeShiftHourProgress(now)}"
        val companyName = runCatching {
            FirebaseSyncManager.get(app).getActiveCompanyProfile().companyName.ifBlank { "Saboo Silk Mills" }
        }.getOrDefault("Saboo Silk Mills")

        val fullScreenIntent = Intent(app, MasterHourlyReminderActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_IS_TEST, isTest)
            putExtra(EXTRA_MESSAGE, message)
            putExtra(EXTRA_SHIFT_BADGE, shiftBadge)
            putExtra(EXTRA_PROGRESS_LINE, progressLine)
            putExtra(EXTRA_COMPANY_NAME, companyName)
        }
        val fullScreenPi = PendingIntent.getActivity(app, 9455, fullScreenIntent, piFlags())
        val dismissPi = broadcastPi(app, ACTION_DISMISS, 9456)
        val snoozePi = broadcastPi(app, ACTION_SNOOZE_NOW, 9457)
        val mutePi = broadcastPi(app, ACTION_MUTE_SHIFT, 9458)

        val timeLabel = MasterHourlyReminderStore.formatTimeShort(now.timeInMillis)
        val wantsFullScreen = cfg.alertStyle == MasterHourlyReminderStore.STYLE_FULL_SCREEN || cfg.fullScreenOverApps

        val notifBuilder = NotificationCompat.Builder(app, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_hajri_logo)
            .setContentTitle("Hourly Duty Reminder ($timeLabel)")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$message\n$shiftBadge • $companyName"))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(fullScreenPi)
            .addAction(0, "Dismiss", dismissPi)
            .addAction(0, "Snooze ${cfg.snoozeMinutes}m", snoozePi)
            .addAction(0, "Mute Shift", mutePi)

        if (wantsFullScreen) {
            notifBuilder.setFullScreenIntent(fullScreenPi, true)
        }

        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        runCatching { nm?.notify(NOTIFICATION_ID, notifBuilder.build()) }

        val canOverlay = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(app)
        val pm = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val screenOff = pm != null && !pm.isInteractive

        if (wantsFullScreen && (isTest || canOverlay || screenOff)) {
            runCatching { app.startActivity(fullScreenIntent) }
        } else if (cfg.speakAloud && cfg.alertStyle != MasterHourlyReminderStore.STYLE_CHIME_ONLY) {
            speakOnceInBackground(app, message, cfg)
        }
    }

    private fun speakOnceInBackground(context: Context, text: String, cfg: MasterHourlyReminderStore.Config) {
        var ttsRef: TextToSpeech? = null
        ttsRef = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val loc = if (cfg.ttsLanguage == MasterHourlyReminderStore.LANG_EN_IN) {
                    Locale("en", "IN")
                } else {
                    Locale("hi", "IN")
                }
                ttsRef?.language = loc
                ttsRef?.setSpeechRate(cfg.ttsSpeechRate)
                ttsRef?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "master_bg_hourly")
            }
        }
    }
}
