package com.autohajri.tracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Records a worker's voluntary response as self-reported, never as GPS attendance. */
class GuardianConfirmationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_CONFIRM) {
            GuardianEngine.recordSelfConfirmation(
                context.applicationContext,
                intent.getStringExtra("shift") ?: "UNKNOWN",
                intent.getStringExtra("duty_date") ?: "UNKNOWN"
            )
            NotificationHelper.show(
                context,
                "Confirmation received",
                "Your response was saved separately. GPS-verified attendance rules remain unchanged.",
                1003
            )
        }
    }
    companion object { const val ACTION_CONFIRM = "com.autohajri.tracker.CONFIRM_WORKER_PRESENT" }
}
