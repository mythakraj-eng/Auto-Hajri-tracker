package com.autohajri.tracker

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

object NotificationHelper {
    private const val CHANNEL_ID = "auto_hajri_channel"
    private const val GUARDIAN_CHANNEL_ID = "auto_hajri_guardian_channel"

    private fun ensureChannel(context: Context, id: String, name: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(id, name, NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
    }

    private fun notificationsAllowed(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
    }

    fun show(context: Context, title: String, message: String, id: Int = 1001) {
        ensureChannel(context, CHANNEL_ID, "Auto Hajri Alerts")
        if (!notificationsAllowed(context)) return
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_hajri_logo)
            .setContentTitle(title)
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
        NotificationManagerCompat.from(context).notify(id, builder.build())
    }

    /** Fallback request only; its response is explicitly not counted as GPS attendance. */
    fun showConfirmationPrompt(context: Context, shift: String, dutyDate: String) {
        ensureChannel(context, GUARDIAN_CHANNEL_ID, "Auto Hajri Monitoring Checks")
        if (!notificationsAllowed(context)) return
        val intent = Intent(context, GuardianConfirmationReceiver::class.java).apply {
            action = GuardianConfirmationReceiver.ACTION_CONFIRM
            putExtra("shift", shift)
            putExtra("duty_date", dutyDate)
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context, 6102, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, GUARDIAN_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_hajri_logo)
            .setContentTitle("Auto Hajri needs a check")
            .setContentText("Automatic location evidence is unavailable. If you are on duty, confirm here.")
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                "Automatic location evidence for your $shift shift ($dutyDate) has not refreshed. " +
                    "Your response is saved as self-confirmation only and will not be treated as GPS-verified attendance."
            ))
            .addAction(R.drawable.ic_hajri_logo, "I'm on duty", pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(context).notify(1004, notification)
    }
}
