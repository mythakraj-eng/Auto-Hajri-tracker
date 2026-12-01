package com.autohajri.tracker

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.Calendar
import java.util.concurrent.TimeUnit

class AutoAbsentWorker(
    context: Context,
    params: WorkerParameters
) : Worker(context, params) {

    override fun doWork(): Result {
        checkAndMarkAbsent(applicationContext)
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "auto_hajri_absent_check"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<AutoAbsentWorker>(30, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        fun checkAndMarkAbsent(context: Context) {
            val store = AttendanceStore(context)
            val cfg = store.getConfig()
            if (!cfg.isSet) return

            val cal = Calendar.getInstance()
            if (cal.get(Calendar.DAY_OF_WEEK) == cfg.weekOffDay) return

            val nowMinutes = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
            val cutoffMinutes = cfg.cutoffHour * 60 + cfg.cutoffMinute

            if (nowMinutes >= cutoffMinutes) {
                val today = store.todayStr()
                if (store.getRecord(today) == null) {
                    val marked = store.markAttendance(today, "ABSENT", "Auto Cutoff", overwrite = false)
                    if (marked) {
                        NotificationHelper.show(
                            context,
                            "Auto Hajri: Absent Marked",
                            "Cutoff time ke baad duty entry nahi mili, isliye aaj Absent mark hua.",
                            id = 1002
                        )
                    }
                }
            }
        }
    }
}
