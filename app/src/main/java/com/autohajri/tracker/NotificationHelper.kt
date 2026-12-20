package com.autohajri.tracker

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File

/**
 * V10.4 Smart Zero-Noise Notification & Doze-Shield Helper:
 * - Zero sound & zero vibration (IMPORTANCE_LOW) so workers are never disturbed.
 * - Keeps Vivo/Oppo/Realme/Xiaomi alive 24x7 via Foreground Service status pill.
 * - Shows live "⏳ Working..." & "✅ Hajri Locked (P / PP)" status.
 * - Shows 1-Tap "⚠️ GPS Band Hai" alert (opens Location Settings) & "⬇ Update Ready" alert (1-tap APK install).
 */
object NotificationHelper {

    const val CHANNEL_STATUS_ID = "autohajri_silent_status_v104"
    const val CHANNEL_ALERTS_ID = "autohajri_smart_alerts_v104"
    const val CHANNEL_REMINDERS_ID = "autohajri_master_reminders_v1114"
    const val CHANNEL_OTA_VOICE_ID = "autohajri_ota_voice_v1129"

    const val NOTIF_ID_FOREGROUND_STATUS = 1001
    const val NOTIF_ID_GPS_WARNING = 1003
    const val NOTIF_ID_OTA_UPDATE = 1004

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val statusChannel = NotificationChannel(
                CHANNEL_STATUS_ID,
                "Auto Hajri Live Shift Status (Silent)",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Shows live Working... and P / PP verified attendance status silently"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            val alertChannel = NotificationChannel(
                CHANNEL_ALERTS_ID,
                "Auto Hajri GPS & Update Alerts",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Alerts when GPS is turned off or a new app update is ready to install"
                setSound(null, null)
                enableVibration(false)
            }
            val reminderChannel = NotificationChannel(
                CHANNEL_REMINDERS_ID,
                "Master Reminders & Important Updates",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "High-priority heads-up reminders and update alerts from Master Admin"
                enableVibration(true)
                enableLights(true)
                setShowBadge(true)
            }
            nm.createNotificationChannel(statusChannel)
            nm.createNotificationChannel(alertChannel)
            nm.createNotificationChannel(reminderChannel)
            val otaVoiceUri = Uri.parse("android.resource://${context.packageName}/${R.raw.v1113_update_intro}")
            val otaAudioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val otaVoiceChannel = NotificationChannel(
                CHANNEL_OTA_VOICE_ID,
                "Auto Hajri Update Voice Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Plays Kore Hindi voice alert when a new Auto Hajri update is ready"
                setSound(otaVoiceUri, otaAudioAttrs)
                enableVibration(true)
                enableLights(true)
                setShowBadge(true)
            }
            nm.createNotificationChannel(otaVoiceChannel)
        }
    }

    fun isNotificationsAllowed(context: Context): Boolean {
        val permOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val sysOk = runCatching { NotificationManagerCompat.from(context).areNotificationsEnabled() }.getOrDefault(true)
        return permOk && sysOk
    }

    private fun canPostNotifications(context: Context): Boolean = isNotificationsAllowed(context)

    fun showMasterReminderNotification(context: Context, title: String, message: String, id: Int = 9913) {
        val appCtx = context.applicationContext
        ensureChannels(appCtx)
        if (!canPostNotifications(appCtx)) return
        runCatching {
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val openIntent = Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("extra_open_ota_dialog", true)
            }
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val contentPi = PendingIntent.getActivity(appCtx, id, openIntent, piFlags)
            val notif = NotificationCompat.Builder(appCtx, CHANNEL_REMINDERS_ID)
                .setSmallIcon(R.drawable.ic_hajri_logo)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setAutoCancel(true)
                .setContentIntent(contentPi)
                .build()
            nm.notify(id, notif)
        }
    }

    fun showMasterQuestionNotification(
        context: Context,
        notifId: Int,
        title: String,
        message: String,
        positiveLabel: String,
        positivePi: PendingIntent,
        negativeLabel: String,
        negativePi: PendingIntent,
        contentPi: PendingIntent
    ) {
        val appCtx = context.applicationContext
        ensureChannels(appCtx)
        if (!canPostNotifications(appCtx)) return
        runCatching {
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val notif = NotificationCompat.Builder(appCtx, CHANNEL_REMINDERS_ID)
                .setSmallIcon(R.drawable.ic_hajri_logo)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(contentPi)
                .addAction(0, positiveLabel, positivePi)
                .addAction(0, negativeLabel, negativePi)
                .build()
            nm.notify(notifId, notif)
        }
    }

    fun buildForegroundStatusNotification(context: Context, title: String, message: String): Notification {
        ensureChannels(context)
        val appCtx = context.applicationContext
        val openIntent = Intent(appCtx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val contentPi = PendingIntent.getActivity(appCtx, 101, openIntent, piFlags)

        return NotificationCompat.Builder(appCtx, CHANNEL_STATUS_ID)
            .setSmallIcon(R.drawable.ic_hajri_logo)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(contentPi)
            .build()
    }

    fun show(context: Context, title: String, message: String, id: Int = NOTIF_ID_FOREGROUND_STATUS) {
        val appCtx = context.applicationContext
        ensureChannels(appCtx)
        if (!canPostNotifications(appCtx)) return
        runCatching {
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val openIntent = Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val contentPi = PendingIntent.getActivity(appCtx, id, openIntent, piFlags)
            val notif = NotificationCompat.Builder(appCtx, CHANNEL_STATUS_ID)
                .setSmallIcon(R.drawable.ic_hajri_logo)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setAutoCancel(id != NOTIF_ID_FOREGROUND_STATUS)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setContentIntent(contentPi)
                .build()
            nm.notify(id, notif)
        }
    }

    fun showGpsDisabledWarning(context: Context) {
        val appCtx = context.applicationContext
        val p = appCtx.getSharedPreferences("auto_hajri_v116_opt", Context.MODE_PRIVATE)
        val lastGpsWarn = p.getLong("last_gps_warn_ms", 0L)
        if (lastGpsWarn > 0L && (System.currentTimeMillis() - lastGpsWarn) < 12L * 3600_000L) return
        p.edit().putLong("last_gps_warn_ms", System.currentTimeMillis()).apply()
        ensureChannels(appCtx)
        if (!canPostNotifications(appCtx)) return
        runCatching {
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val locIntent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getActivity(appCtx, NOTIF_ID_GPS_WARNING, locIntent, piFlags)
            val notif = NotificationCompat.Builder(appCtx, CHANNEL_REMINDERS_ID)
                .setSmallIcon(R.drawable.ic_hajri_logo)
                .setContentTitle("📍 Phone ka GPS Band Hai!")
                .setContentText("Auto Hajri lagne ke liye 1 tap mein Location ON karein.")
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .addAction(0, "Location ON Karein", pi)
                .setContentIntent(pi)
                .build()
            nm.notify(NOTIF_ID_GPS_WARNING, notif)
        }
    }

    fun clearGpsWarning(context: Context) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(NOTIF_ID_GPS_WARNING)
            context.applicationContext.getSharedPreferences("auto_hajri_v116_opt", Context.MODE_PRIVATE).edit().putLong("last_gps_warn_ms", 0L).apply()
        }
    }

    fun showUpdateReadyNotification(context: Context, versionName: String) {
        val appCtx = context.applicationContext
        ensureChannels(appCtx)
        if (!canPostNotifications(appCtx)) return
        runCatching {
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val openIntent = Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getActivity(
                appCtx,
                NOTIF_ID_OTA_UPDATE,
                openIntent,
                piFlags
            )
            val otaVoiceUri = Uri.parse("android.resource://${appCtx.packageName}/${R.raw.v1113_update_intro}")
            val notif = NotificationCompat.Builder(appCtx, CHANNEL_OTA_VOICE_ID)
                .setSmallIcon(R.drawable.ic_hajri_logo)
                .setContentTitle("⬇️ Auto Hajri v$versionName Update Ready")
                .setContentText("Naya update aa gaya hai — 1 tap mein update karne ke liye yahan dabayein.")
                .setSound(otaVoiceUri)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(NOTIF_ID_OTA_UPDATE, notif)
        }
    }

    fun showConfirmationPrompt(context: Context, shift: String, dutyDate: String) {
        AutoHajriForegroundService.syncLiveNotification(context)
    }
}
