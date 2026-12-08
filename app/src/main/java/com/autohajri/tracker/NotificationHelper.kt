package com.autohajri.tracker

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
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
    const val CHANNEL_GATE_PUNCH_ID = "autohajri_gate_punch_v12"

    const val NOTIF_ID_FOREGROUND_STATUS = 1001
    const val NOTIF_ID_GPS_WARNING = 1003
    const val NOTIF_ID_OTA_UPDATE = 1004
    const val NOTIF_ID_GATE_PUNCH = 1012

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val statusChannel = NotificationChannel(
                CHANNEL_STATUS_ID,
                "Auto Hajri Live Shift Status (Silent)",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows live Working... and P / PP verified attendance status silently"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            val alertChannel = NotificationChannel(
                CHANNEL_ALERTS_ID,
                "Auto Hajri GPS & Update Alerts",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Alerts when GPS is turned off or a new app update is ready to install"
                setSound(null, null)
                enableVibration(false)
            }
            val gateChannel = NotificationChannel(
                CHANNEL_GATE_PUNCH_ID,
                "Auto Hajri Gate IN / OUT Punch",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Full-screen TAP IN and TAP OUT attendance gate prompts"
                enableVibration(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(statusChannel)
            nm.createNotificationChannel(alertChannel)
            nm.createNotificationChannel(gateChannel)
        }
    }

    private fun canPostNotifications(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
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
            .setPriority(NotificationCompat.PRIORITY_LOW)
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
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(contentPi)
                .build()
            nm.notify(id, notif)
        }
    }

    fun showGpsDisabledWarning(context: Context) {
        val appCtx = context.applicationContext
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
            val notif = NotificationCompat.Builder(appCtx, CHANNEL_ALERTS_ID)
                .setSmallIcon(R.drawable.ic_hajri_logo)
                .setContentTitle("⚠️ Phone ka GPS Band Hai!")
                .setContentText("Auto Hajri lagne ke liye yahan tap karke GPS chalu karein.")
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(pi)
                .build()
            nm.notify(NOTIF_ID_GPS_WARNING, notif)
            if (!BuildConfig.IS_MASTER_APP) {
                HindiVoiceAnnouncer.playOnceMaxLoud(appCtx, R.raw.v12_warn_gps_off)
            }
        }
    }

    fun clearGpsWarning(context: Context) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(NOTIF_ID_GPS_WARNING)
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
            val notif = NotificationCompat.Builder(appCtx, CHANNEL_ALERTS_ID)
                .setSmallIcon(R.drawable.ic_hajri_logo)
                .setContentTitle("✨ Auto Hajri v$versionName Update Available")
                .setContentText("Tap to download & install the latest verified update")
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(NOTIF_ID_OTA_UPDATE, notif)
        }
    }

    fun showPreDownloadedUpdateReady(context: Context, versionName: String, apkFile: File) {
        val appCtx = context.applicationContext
        ensureChannels(appCtx)
        if (!canPostNotifications(appCtx)) return
        runCatching {
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val apkUri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                FileProvider.getUriForFile(appCtx, "${appCtx.packageName}.fileprovider", apkFile)
            } else {
                Uri.fromFile(apkFile)
            }
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getActivity(appCtx, NOTIF_ID_OTA_UPDATE, installIntent, piFlags)
            val notif = NotificationCompat.Builder(appCtx, CHANNEL_ALERTS_ID)
                .setSmallIcon(R.drawable.ic_hajri_logo)
                .setContentTitle("⬇ Auto Hajri v$versionName Ready (100% Downloaded)")
                .setContentText("Naya update background mein download ho gaya hai — Install karne ke liye yahan tap karein.")
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(pi)
                .build()
            nm.notify(NOTIF_ID_OTA_UPDATE, notif)
        }
    }

    fun showConfirmationPrompt(context: Context, shift: String, dutyDate: String) {
        AutoHajriForegroundService.syncLiveNotification(context)
    }

    fun showGatePunchFullScreenPrompt(context: Context, mode: String, shift: String, dutyDate: String) {
        val appCtx = context.applicationContext
        ensureChannels(appCtx)
        if (!canPostNotifications(appCtx)) return
        runCatching {
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val fullIntent = Intent(appCtx, GatePunchActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(GatePunchActivity.EXTRA_MODE, mode)
                putExtra(GatePunchActivity.EXTRA_SHIFT, shift)
                putExtra(GatePunchActivity.EXTRA_DUTY_DATE, dutyDate)
            }
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val fullPi = PendingIntent.getActivity(appCtx, NOTIF_ID_GATE_PUNCH, fullIntent, piFlags)
            val isIn = mode == GatePunchTrigger.MODE_IN
            val title = if (isIn) "🟢 TAP IN — Start $shift Duty" else "✅ TAP OUT — Lock Today's Hajri (P)"
            val body = if (isIn) {
                "You arrived at company gate. Tap IN now to start your verified shift."
            } else {
                "Shift end window open! Tap OUT now to lock your Hajri (P) before leaving."
            }
            val notif = NotificationCompat.Builder(appCtx, CHANNEL_GATE_PUNCH_ID)
                .setSmallIcon(R.drawable.ic_hajri_logo)
                .setContentTitle(title)
                .setContentText(body)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setAutoCancel(false)
                .setContentIntent(fullPi)
                .setFullScreenIntent(fullPi, true)
                .build()
            nm.notify(NOTIF_ID_GATE_PUNCH, notif)
        }
    }

    fun clearGatePunchPrompt(context: Context) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(NOTIF_ID_GATE_PUNCH)
        }
    }
}
