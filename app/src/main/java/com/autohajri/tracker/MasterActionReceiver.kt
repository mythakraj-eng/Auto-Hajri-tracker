package com.autohajri.tracker

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.Toast

/**
 * V11.16 Non-exported BroadcastReceiver for 1-Tap Master Question Notification Actions.
 * Handles Archive (Left), Move Unit, Switch Master Unit, and 7-day Snooze directly from
 * the Android notification shade without opening the app.
 */
class MasterActionReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_ARCHIVE_WORKER = "com.autohajri.tracker.ACTION_ARCHIVE_WORKER"
        const val ACTION_MOVE_WORKER_UNIT = "com.autohajri.tracker.ACTION_MOVE_WORKER_UNIT"
        const val ACTION_SWITCH_MASTER_UNIT = "com.autohajri.tracker.ACTION_SWITCH_MASTER_UNIT"
        const val ACTION_SNOOZE_QUESTION = "com.autohajri.tracker.ACTION_SNOOZE_QUESTION"

        const val EXTRA_NOTIF_ID = "notif_id"
        const val EXTRA_DEVICE_ID = "device_id"
        const val EXTRA_WORKER_NAME = "worker_name"
        const val EXTRA_TARGET_COMPANY = "target_company"
        const val EXTRA_REASON = "reason"
        const val EXTRA_QUESTION_KEY = "question_key"
        const val EXTRA_LAT = "lat"
        const val EXTRA_LNG = "lng"
        const val EXTRA_RADIUS = "radius"

        private const val SNOOZE_PREFS = "master_question_snooze_v1116"
        private const val SNOOZE_DURATION_MS = 7L * 24L * 3600L * 1000L

        fun isSnoozed(context: Context, key: String): Boolean {
            val prefs = context.applicationContext.getSharedPreferences(SNOOZE_PREFS, Context.MODE_PRIVATE)
            val until = prefs.getLong("snooze_$key", 0L)
            return System.currentTimeMillis() < until
        }

        fun snooze(context: Context, key: String, durationMs: Long = SNOOZE_DURATION_MS) {
            context.applicationContext.getSharedPreferences(SNOOZE_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putLong("snooze_$key", System.currentTimeMillis() + durationMs)
                .apply()
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val appCtx = context.applicationContext
        val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, 0)
        if (notifId != 0) {
            runCatching {
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(notifId)
            }
        }

        val action = intent.action ?: return
        val deviceId = intent.getStringExtra(EXTRA_DEVICE_ID).orEmpty()
        val workerName = intent.getStringExtra(EXTRA_WORKER_NAME).orEmpty()
        val targetCompany = intent.getStringExtra(EXTRA_TARGET_COMPANY).orEmpty()
        val reason = intent.getStringExtra(EXTRA_REASON).orEmpty()
        val qKey = intent.getStringExtra(EXTRA_QUESTION_KEY).orEmpty()

        val pending = goAsync()
        val fb = FirebaseSyncManager.get(appCtx)
        val mainHandler = Handler(Looper.getMainLooper())

        fun finishWithToast(msg: String) {
            mainHandler.post {
                Toast.makeText(appCtx, msg, Toast.LENGTH_LONG).show()
                pending.finish()
            }
        }

        when (action) {
            ACTION_ARCHIVE_WORKER -> {
                if (deviceId.isBlank()) {
                    pending.finish()
                    return
                }
                fb.archiveWorkerAsLeft(deviceId, reason.ifBlank { "LEFT_COMPANY" }) { ok ->
                    if (ok && qKey.isNotBlank()) snooze(appCtx, qKey, 365L * 24L * 3600L * 1000L)
                    finishWithToast(
                        if (ok) "📦 $workerName archived as Left Company (all past records kept safe)."
                        else "⚠️ Firebase sync failed. Please try inside app."
                    )
                }
            }
            ACTION_MOVE_WORKER_UNIT -> {
                if (deviceId.isBlank() || targetCompany.isBlank()) {
                    pending.finish()
                    return
                }
                fb.reassignWorkerCompany(deviceId, targetCompany, pushCompanyGpsSeed = true) { ok ->
                    if (ok && qKey.isNotBlank()) snooze(appCtx, qKey)
                    finishWithToast(
                        if (ok) "🔄 $workerName moved to $targetCompany (past Hajri kept)."
                        else "⚠️ Failed to move worker."
                    )
                }
            }
            ACTION_SWITCH_MASTER_UNIT -> {
                val lat = intent.getDoubleExtra(EXTRA_LAT, 0.0)
                val lng = intent.getDoubleExtra(EXTRA_LNG, 0.0)
                val rad = intent.getFloatExtra(EXTRA_RADIUS, 150f)
                if (targetCompany.isBlank() || lat == 0.0 || lng == 0.0) {
                    pending.finish()
                    return
                }
                fb.switchMasterSelfCompany(targetCompany, lat, lng, rad) { ok ->
                    if (qKey.isNotBlank()) snooze(appCtx, qKey)
                    finishWithToast(
                        if (ok) "🏭 Switched your active company to $targetCompany (earlier records preserved)."
                        else "⚠️ Could not switch company."
                    )
                }
            }
            ACTION_SNOOZE_QUESTION -> {
                if (qKey.isNotBlank()) snooze(appCtx, qKey)
                if (deviceId.isNotBlank()) {
                    fb.dismissWorkerSwitchSignal(deviceId) {
                        finishWithToast("✓ Kept active. Reminder snoozed for 7 days.")
                    }
                } else {
                    finishWithToast("✓ Reminder snoozed for 7 days.")
                }
            }
            else -> pending.finish()
        }
    }
}
