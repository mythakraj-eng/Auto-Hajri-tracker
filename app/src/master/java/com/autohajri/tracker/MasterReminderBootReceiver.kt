package com.autohajri.tracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * V11.16 Master-Only Boot & Time-Change Receiver to keep Hourly Duty Reminders armed after reboot.
 */
class MasterReminderBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED -> {
                MasterHourlyReminderScheduler.syncSchedule(context.applicationContext)
            }
        }
    }
}
