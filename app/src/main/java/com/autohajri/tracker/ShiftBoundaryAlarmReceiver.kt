package com.autohajri.tracker

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.Calendar

/**
 * Upgrade 3: Shift-Boundary Doze-Piercing Alarm Pulses (08:02, 08:18, 20:02, 20:18).
 */
class ShiftBoundaryAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        ActiveDwellVerificationWorker.triggerImmediateCheck(app)
        scheduleNextBoundaryPulse(app)
    }

    companion object {
        private const val ACTION_BOUNDARY_PULSE = "com.autohajri.tracker.ACTION_SHIFT_BOUNDARY_PULSE"
        private const val REQ_CODE = 8018

        private val PULSE_SLOTS = listOf(
            8 to 2,
            8 to 18,
            20 to 2,
            20 to 18
        )

        fun nextPulseEpochMs(now: Calendar = Calendar.getInstance()): Long {
            val candidates = mutableListOf<Long>()
            for (dayOffset in 0..1) {
                for ((h, m) in PULSE_SLOTS) {
                    val cal = (now.clone() as Calendar).apply {
                        add(Calendar.DAY_OF_MONTH, dayOffset)
                        set(Calendar.HOUR_OF_DAY, h)
                        set(Calendar.MINUTE, m)
                        set(Calendar.SECOND, 5)
                        set(Calendar.MILLISECOND, 0)
                    }
                    if (cal.timeInMillis > now.timeInMillis + 15_000L) {
                        candidates.add(cal.timeInMillis)
                    }
                }
            }
            return candidates.minOrNull() ?: (now.timeInMillis + 3600_000L)
        }

        fun scheduleNextBoundaryPulse(context: Context) {
            val app = context.applicationContext
            val am = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(app, ShiftBoundaryAlarmReceiver::class.java).apply {
                action = ACTION_BOUNDARY_PULSE
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getBroadcast(app, REQ_CODE, intent, flags)
            val triggerAtMs = nextPulseEpochMs()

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
}
