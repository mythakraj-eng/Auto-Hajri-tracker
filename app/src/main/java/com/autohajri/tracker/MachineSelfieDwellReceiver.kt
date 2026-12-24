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
 * V11.28 Zero-Background OS Hardware Machine Selfie Prompt Windows:
 * - ZERO foreground service, ZERO WorkManager polling, ZERO battery drain.
 * - Shift IN (Arrival): GEOFENCE_TRANSITION_DWELL at 15 min -> high-priority notification active for 15..30 min window
 *   (+ 1 gentle reminder at 25 min if pending), tap opens Front Camera directly.
 * - Shift OUT (Pre-End): Scheduled 45 min before shift end (19:15 Day / 07:15 Night) -> active for 45..30 min pre-end
 *   window (+ 1 gentle reminder at 35 min before end if pending), tap opens Front Camera directly.
 */
class MachineSelfieDwellReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_COMPANY_DWELL_1H = "com.autohajri.tracker.ACTION_COMPANY_DWELL_1H"
        const val ACTION_SELFIE1_REMINDER = "com.autohajri.tracker.ACTION_SELFIE1_REMINDER"
        const val ACTION_SHIFT_END_SELFIE2 = "com.autohajri.tracker.ACTION_SHIFT_END_SELFIE2"
        const val ACTION_SELFIE2_REMINDER = "com.autohajri.tracker.ACTION_SELFIE2_REMINDER"
        const val EXTRA_OPEN_SELFIE_SLOT = "extra_open_selfie_slot"
        const val EXTRA_OPEN_SELFIE_DATE = "extra_open_selfie_date"
        private const val GEOFENCE_ID = "autohajri_company_dwell_15m"
        private const val CHANNEL_SELFIE_PROMPT = "autohajri_selfie_prompts"
        private const val NOTIF_ID_SELFIE = 9241
        private const val WINDOW_FULL_MS = 15 * 60 * 1000L
        private const val REMINDER_DELAY_MS = 10 * 60 * 1000L
        private const val WINDOW_REMINDER_MS = 5 * 60 * 1000L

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
                .setLoiteringDelay(15 * 60 * 1000) // Trigger at 15 min after duty arrival (15-30 min window)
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
                val client = LocationServices.getGeofencingClient(appCtx)
                client.removeGeofences(listOf("autohajri_company_dwell_1h"))
                client.addGeofences(request, pi)
            }
        }

        fun scheduleShiftEndSelfie2Prompt(context: Context, dateStr: String) {
            val appCtx = context.applicationContext
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val now = Calendar.getInstance()
            val hour = now.get(Calendar.HOUR_OF_DAY)
            val target = Calendar.getInstance()
            // 45 min before shift end (8:00-8:00 shift -> 19:15 Day / 07:15 Night), active until 30 min before end
            if (hour in 8..19) {
                target.set(Calendar.HOUR_OF_DAY, 19)
                target.set(Calendar.MINUTE, 15)
                target.set(Calendar.SECOND, 0)
            } else {
                if (hour >= 20) target.add(Calendar.DAY_OF_YEAR, 1)
                target.set(Calendar.HOUR_OF_DAY, 7)
                target.set(Calendar.MINUTE, 15)
                target.set(Calendar.SECOND, 0)
            }
            if (target.timeInMillis <= System.currentTimeMillis() + 60_000L) return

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

        private fun scheduleReminder(context: Context, action: String, reqCode: Int, dateStr: String) {
            val appCtx = context.applicationContext
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(appCtx, MachineSelfieDwellReceiver::class.java).apply {
                this.action = action
                putExtra(EXTRA_OPEN_SELFIE_DATE, dateStr)
            }
            val pi = PendingIntent.getBroadcast(
                appCtx,
                reqCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            runCatching {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + REMINDER_DELAY_MS, pi)
            }
        }

        fun cancelSelfiePrompt(context: Context, slot: Int) {
            val appCtx = context.applicationContext
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(NOTIF_ID_SELFIE + slot)
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val action = if (slot == 1) ACTION_SELFIE1_REMINDER else ACTION_SELFIE2_REMINDER
            val reqCode = if (slot == 1) 9243 else 9244
            val pi = PendingIntent.getBroadcast(
                appCtx,
                reqCode,
                Intent(appCtx, MachineSelfieDwellReceiver::class.java).apply { this.action = action },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            runCatching { am.cancel(pi) }
        }

        fun postMasterSelfieRequestNotification(context: Context, dateStr: String, slot: Int) {
            postSelfiePromptNotification(
                context = context,
                dateStr = dateStr,
                slot = slot,
                title = "👑 Master ne Fresh Machine Selfie maangi hai",
                body = "Tap karke Front Camera se machine ke saath Selfie $slot capture karein.",
                timeoutMs = 30 * 60 * 1000L
            )
        }

        private fun postSelfiePromptNotification(
            context: Context,
            dateStr: String,
            slot: Int,
            title: String,
            body: String,
            timeoutMs: Long
        ) {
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
                .setTimeoutAfter(timeoutMs)
                .setContentIntent(contentPi)
                .addAction(android.R.drawable.ic_menu_camera, "📷 Open Front Camera", contentPi)
                .build()

            nm.notify(NOTIF_ID_SELFIE + slot, notif)
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val store = AttendanceStore(context)
        val (_, dutyDate) = store.resolveShiftAndDutyDate()

        // V11.36: Hardware 15-min company dwell ALWAYS triggers Auto P presence verification (even for selfie-exempt workers)
        if (action == ACTION_COMPANY_DWELL_1H) {
            val dwellEvent = GeofencingEvent.fromIntent(intent)
            if (dwellEvent != null && dwellEvent.hasError()) return
            if (dwellEvent != null && dwellEvent.geofenceTransition != Geofence.GEOFENCE_TRANSITION_DWELL) return
            if (!BuildConfig.IS_MASTER_APP) {
                runCatching { ActiveDwellVerificationWorker.triggerImmediateCheck(context.applicationContext) }
            }
        }

        val localDevId = runCatching { FirebaseSyncManager.get(context).deviceId() }.getOrDefault("")
        if (localDevId.isNotBlank() && MachineSelfieManager.isWorkerSelfieExempt(context, localDevId)) {
            return
        }
        when (action) {
            ACTION_COMPANY_DWELL_1H -> {

                if (MachineSelfieManager.getSelfieEntry(context, dutyDate, 1) == null) {
                    postSelfiePromptNotification(
                        context = context,
                        dateStr = dutyDate,
                        slot = 1,
                        title = "📷 Machine Selfie 1 (Shift IN)",
                        body = "Duty par aaye 15 min ho gaye — tap karke Front Camera se machine ke saath Selfie 1 lein.",
                        timeoutMs = WINDOW_FULL_MS
                    )
                    scheduleReminder(context, ACTION_SELFIE1_REMINDER, 9243, dutyDate)
                }
            }
            ACTION_SELFIE1_REMINDER -> {
                val dateStr = intent.getStringExtra(EXTRA_OPEN_SELFIE_DATE) ?: dutyDate
                if (MachineSelfieManager.getSelfieEntry(context, dateStr, 1) == null) {
                    postSelfiePromptNotification(
                        context = context,
                        dateStr = dateStr,
                        slot = 1,
                        title = "⏰ Selfie 1 Reminder (Last 5 Min)",
                        body = "Tap karke Front Camera se machine ke saath Selfie 1 capture karein.",
                        timeoutMs = WINDOW_REMINDER_MS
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
                        body = "Duty khatam hone mein 45 min baaki hain — tap karke Front Camera se Selfie 2 lein.",
                        timeoutMs = WINDOW_FULL_MS
                    )
                    scheduleReminder(context, ACTION_SELFIE2_REMINDER, 9244, dateStr)
                }
            }
            ACTION_SELFIE2_REMINDER -> {
                val dateStr = intent.getStringExtra(EXTRA_OPEN_SELFIE_DATE) ?: dutyDate
                val hasS1 = MachineSelfieManager.getSelfieEntry(context, dateStr, 1) != null
                val hasS2 = MachineSelfieManager.getSelfieEntry(context, dateStr, 2) != null
                if (hasS1 && !hasS2) {
                    postSelfiePromptNotification(
                        context = context,
                        dateStr = dateStr,
                        slot = 2,
                        title = "⏰ Selfie 2 Reminder (Last 5 Min)",
                        body = "Shift end se pehle Front Camera se machine ke saath Selfie 2 capture karein.",
                        timeoutMs = WINDOW_REMINDER_MS
                    )
                }
            }
        }
    }
}
