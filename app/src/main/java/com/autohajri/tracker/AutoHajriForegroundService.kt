package com.autohajri.tracker

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat

/**
 * V10.4 Doze-Immunity Foreground Service:
 * Keeps Auto Hajri Pro alive 24x7 on aggressive OEM ROMs (Vivo, Oppo, Realme, Xiaomi)
 * with a silent, zero-sound status pill showing live "⏳ Working..." or "✅ Hajri Verified (P / PP)".
 */
class AutoHajriForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "🟢 Auto Hajri Active"
        val body = intent?.getStringExtra(EXTRA_BODY) ?: "24×7 Automatic GPS & Sensor Guard Running"

        val notif = NotificationHelper.buildForegroundStatusNotification(this, title, body)
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NotificationHelper.NOTIF_ID_FOREGROUND_STATUS,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )
            } else {
                startForeground(NotificationHelper.NOTIF_ID_FOREGROUND_STATUS, notif)
            }
            true
        }.getOrElse {
            runCatching {
                startForeground(NotificationHelper.NOTIF_ID_FOREGROUND_STATUS, notif)
                true
            }.getOrDefault(false)
        }

        if (!started) {
            NotificationHelper.show(this, title, body, NotificationHelper.NOTIF_ID_FOREGROUND_STATUS)
            stopSelf()
        }
        return START_STICKY
    }

    companion object {
        private const val EXTRA_TITLE = "extra_notif_title"
        private const val EXTRA_BODY = "extra_notif_body"

        fun syncLiveNotification(context: Context) {
            val appCtx = context.applicationContext
            val store = AttendanceStore(appCtx)
            val cfg = store.getConfig()
            val (shift, dutyDate) = FullShiftLedgerEngine.resolveShiftWithFinalWindowPriority(appCtx, store)
            val rec = store.getRecord(dutyDate)

            val (title, body) = when (rec?.status) {
                "DOUBLE" -> "✅ Double Hajri Locked (PP)" to "Aaj ki Day + Night (2 Hajri) pakki ho gayi · ${rec.note}"
                "PRESENT" -> "✅ Aaj ki Hajri Locked (P)" to "${rec.note}"
                "SHIFT_CHANGE" -> "✅ Shift Change Locked (P⇄)" to "${rec.note}"
                "WORKING_DOUBLE" -> "⏳ Working Double Duty (P + ⏳)" to "${rec.note}"
                "WORKING" -> "⏳ Working $shift Shift…" to "${rec.note}"
                else -> {
                    if (!cfg.isSet) {
                        "📍 Auto Hajri Setup Ready" to "Company Reference GPS set hone par auto hajri chalu ho jayegi"
                    } else {
                        "🟢 Auto Hajri Guard Active ($shift Window)" to "Company zone mein aate hi Working… aur 40m pehle P/PP apne aap lagegi"
                    }
                }
            }

            val sig = "$title|$body"
            val p = appCtx.getSharedPreferences("auto_hajri_v116_opt", Context.MODE_PRIVATE)
            if (p.getString("last_fg_notif_sig", "") == sig) return
            p.edit().putString("last_fg_notif_sig", sig).apply()

            if (!GeofenceHelper.hasRequiredLocationPermissions(appCtx)) {
                NotificationHelper.show(appCtx, title, body, NotificationHelper.NOTIF_ID_FOREGROUND_STATUS)
                return
            }

            runCatching {
                val intent = Intent(appCtx, AutoHajriForegroundService::class.java).apply {
                    putExtra(EXTRA_TITLE, title)
                    putExtra(EXTRA_BODY, body)
                }
                ContextCompat.startForegroundService(appCtx, intent)
            }.onFailure {
                // If Android 12+ background restriction blocks starting a new foreground service from Doze,
                // update the notification directly via NotificationManager!
                NotificationHelper.show(appCtx, title, body, NotificationHelper.NOTIF_ID_FOREGROUND_STATUS)
            }
        }
    }
}
