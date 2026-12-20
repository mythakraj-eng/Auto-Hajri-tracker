package com.autohajri.tracker

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import java.util.Calendar

/**
 * V11.25 Zero-Background OS Hardware 1-Hour Company Dwell + Shift-End Machine Selfie Prompt:
 * - ZERO foreground service, ZERO WorkManager polling, ZERO battery drain.
 * - Uses Android OS hardware GEOFENCE_TRANSITION_DWELL (loiteringDelay = 60 minutes).
 * - Wakes up ONLY when worker physically stays in company for 1 hour during shift hours -> prompts Selfie 1 (IN).
 * - After Selfie 1 is taken, schedules a single lightweight shift-end prompt (07:00 PM Day / 07:00 AM Night) for Selfie 2 (OUT).
 */
class MachineSelfieDwellReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_COMPANY_DWELL_1H = "com.autohajri.tracker.ACTION_COMPANY_DWELL_1H"
        const val ACTION_SHIFT_END_SELFIE2 = "com.autohajri.tracker.ACTION_SHIFT_END_SELFIE2"
        const val EXTRA_OPEN_SELFIE_SLOT = "extra_open_selfie_slot"
        const val EXTRA_OPEN_SELFIE_DATE = "extra_open_selfie_date"
        private const val GEOFENCE_ID = "autohajri_company_dwell_1h"
        private const val CHANNEL_SELFIE_PROMPT = "autohajri_selfie_prompts"
        private const val NOTIF_ID_SELFIE = 9241

        @SuppressLint("MissingPermission")
        fun registerOneHourCompanyDwell(context: Context, store: AttendanceStore) {
            val appCtx = context.applicationContext
            val cfg = store.getConfig()
            if (!cfg.isSet) return
            val hasFine = ContextCompat.checkSelfPermission(appCtx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (!hasFine) return

            val geofence = Geofence.Builder()
                .setRequestId(GEOFENCE_ID)
                .setCircularRegion(cfg.lat, cfg.lng, cfg.radiusMeters.coerceIn(100f, 350f))
                .setExpirationDuration(Geofence.NEVER_EXPIRE)
                .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_DWELL)
                .setLoiteringDelay(60 * 60 * 1000) // Exact 1 hour inside company
                .build()

            val request = GeofencingRequest.Builder()
                .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_DWELL)
                .addGeofence(geofence)
                .build()

            val intent = Intent(appCtx, MachineSelfieDwellReceiver::class.java).apply {
                action = ACTION_COMPANY_DWELL_1H
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getBroadcast(appCtx, 9240, intent, flags)
            runCatching {
                LocationServices.getGeofencingClient(appCtx).addGeofences(request, pi)
            }
        }

        fun scheduleShiftEndSelfie2Prompt(context: Context, dateStr: String) {
            val appCtx = context.applicationContext
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val now = Calendar.getInstance()
            val hour = now.get(Calendar.HOUR_OF_DAY)
            val target = Calendar.getInstance().apply {
                if (hour in 8..19) {
                    // Day shift: prompt at 7:00 PM (19:00)
                    set(Calendar.HOUR_OF_DAY, 19)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    if (timeInMillis <= System.currentTimeMillis() + 60_000L) return
                } else {
                    // Night shift: prompt at 7:00 AM (07:00)
                    if (hour >= 20) add(Calendar.DAY_OF_YEAR, 1)
                    set(Calendar.HOUR_OF_DAY, 7)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    if (timeInMillis <= System.currentTimeMillis() + 60_000L) return
                }
            }

            val intent = Intent(appCtx, MachineSelfieDwellReceiver::class.java).apply {
                action = ACTION_SHIFT_END_SELFIE2
                putExtra(EXTRA_OPEN_SELFIE_DATE, dateStr)
            }
            val pi = PendingIntent.getBroadcast(
                appCtx,
                9242,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            runCatching {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, target.timeInMillis, pi)
            }
        }

        private fun postSelfiePromptNotification(context: Context, dateStr: String, slot: Int, title: String, body: String) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_SELFIE_PROMPT,
                    "Machine Selfie Prompts",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Prompts worker to capture timestamped selfie with machine"
                }
                nm.createNotificationChannel(ch)
            }

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_OPEN_SELFIE_SLOT, slot)
                putExtra(EXTRA_OPEN_SELFIE_DATE, dateStr)
            }
            val contentPi = PendingIntent.getActivity(
                context,
                9250 + slot,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notif = NotificationCompat.Builder(context, CHANNEL_SELFIE_PROMPT)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(contentPi)
                .addAction(android.R.drawable.ic_menu_camera, "📷 Take Selfie $slot", contentPi)
                .build()

            nm.notify(NOTIF_ID_SELFIE + slot, notif)
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val store = AttendanceStore(context)
        val (_, dutyDate) = store.resolveShiftAndDutyDate()

        when (action) {
            ACTION_COMPANY_DWELL_1H -> {
                val event = GeofencingEvent.fromIntent(intent)
                if (event != null && event.hasError()) return
                if (event != null && event.geofenceTransition != Geofence.GEOFENCE_TRANSITION_DWELL) return

                // Only prompt if Selfie 1 is not yet captured for today's shift
                if (MachineSelfieManager.getSelfieEntry(context, dutyDate, 1) == null) {
                    postSelfiePromptNotification(
                        context = context,
                        dateStr = dutyDate,
                        slot = 1,
                        title = "📷 Machine Selfie 1 (Shift IN)",
                        body = "Company mein 1 ghanta ho gaya hai — tap karke machine ke saath Selfie 1 lein."
                    )
                }
            }
            ACTION_SHIFT_END_SELFIE2 -> {
                val dateStr = intent.getStringExtra(EXTRA_OPEN_SELFIE_DATE) ?: dutyDate
                val hasS1 = MachineSelfieManager.getSelfieEntry(context, dateStr, 1) != null
                val hasS2 = MachineSelfieManager.getSelfieEntry(context, dateStr, 2) != null
                if (hasS1 && !hasS2) {
                    postSelfiePromptNotification(
                        context = context,
                        dateStr = dateStr,
                        slot = 2,
                        title = "📷 Machine Selfie 2 (Shift OUT)",
                        body = "Shift complete hone wali hai — tap karke machine ke saath Selfie 2 lein aur Hajri lock karein."
                    )
                }
            }
        }
    }
}
