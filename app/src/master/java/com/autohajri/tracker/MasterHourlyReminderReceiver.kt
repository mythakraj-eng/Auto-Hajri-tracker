package com.autohajri.tracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * V11.16 Master-Only BroadcastReceiver for Hourly Duty Reminder alarms & notification actions.
 */
class MasterHourlyReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        when (intent.action) {
            MasterHourlyReminderScheduler.ACTION_HOURLY_FIRE -> {
                MasterHourlyReminderScheduler.handleTrigger(app, isTest = false, isSnooze = false)
                MasterHourlyReminderScheduler.syncSchedule(app)
            }
            MasterHourlyReminderScheduler.ACTION_SNOOZE_FIRE -> {
                MasterHourlyReminderScheduler.handleTrigger(app, isTest = false, isSnooze = true)
            }
            MasterHourlyReminderScheduler.ACTION_DISMISS -> {
                MasterHourlyReminderScheduler.cancelNotification(app)
            }
            MasterHourlyReminderScheduler.ACTION_SNOOZE_NOW -> {
                MasterHourlyReminderScheduler.cancelNotification(app)
                MasterHourlyReminderScheduler.scheduleSnooze(app)
            }
            MasterHourlyReminderScheduler.ACTION_MUTE_SHIFT -> {
                MasterHourlyReminderScheduler.cancelNotification(app)
                MasterHourlyReminderStore.muteForRestOfShift(app)
            }
        }
    }
}
