package com.autohajri.tracker

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.Calendar

/**
 * V10.2 Shift-Boundary & Last-40-Minutes Final Commit Alarm Pulses:
 * - 07:20 AM & 07:45 AM: Last-40-Min Final Commit Window for Night Shift (locks P or PP)
 * - 08:02 AM & 08:18 AM: Night Rollover Sweep + Day Shift Start (shows Working... ⏳)
 * - 07:20 PM (19:20) & 07:45 PM (19:45): Last-40-Min Final Commit Window for Day Shift (locks P)
 * - 08:02 PM (20:02) & 08:48 PM (20:48): Day Rollover Sweep + Night Shift Post-Handover Check
 */
class ShiftBoundaryAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        runCatching {
            val store = AttendanceStore(app)
            FullShiftLedgerEngine.finalizeCompletedShiftLedgersIfEligible(app, store)
        }
        GatePunchTrigger.triggerIfNeededOnShiftBoundary(app)
        ActiveDwellVerificationWorker.triggerImmediateCheck(app)
        scheduleNextBoundaryPulse(app)
    }

    companion object {
        private const val ACTION_BOUNDARY_PULSE = "com.autohajri.tracker.ACTION_SHIFT_BOUNDARY_PULSE"
        private const val REQ_CODE = 8018

        private val PULSE_SLOTS = listOf(
            7 to 20,  // 40 minutes before Night Shift ends -> Lock Final P / PP!
            7 to 45,  // 15 minutes before Night Shift ends -> Backup Final Lock!
            8 to 2,   // Night Shift end rollover + Day Shift start
            8 to 18,  // Day Shift 15m dwell -> Start "Working... ⏳"
            19 to 20, // 40 minutes before Day Shift ends (07:20 PM) -> Lock Final P!
            19 to 45, // 15 minutes before Day Shift ends (07:45 PM) -> Backup Final Lock!
            20 to 2,  // Day Shift end rollover
            20 to 48  // Post-handover Night Shift check (after 42m blackout) -> Start "Working... P⏳"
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
