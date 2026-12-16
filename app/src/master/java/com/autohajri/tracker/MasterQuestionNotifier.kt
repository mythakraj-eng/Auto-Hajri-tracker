package com.autohajri.tracker

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * V11.16 Smart Master Question Notifier:
 * Checks synced workers AND Master's own location for company changes,
 * firing interactive 2-button Android notifications so Master can Archive,
 * Move Unit, or Switch Company with 1 tap without even opening the app.
 */
object MasterQuestionNotifier {

    const val EXTRA_OPEN_SWITCH_MY_COMPANY = "open_switch_my_company"
    const val EXTRA_SWITCH_LAT = "switch_lat"
    const val EXTRA_SWITCH_LNG = "switch_lng"
    const val EXTRA_SWITCH_NAME_HINT = "switch_name_hint"
    const val EXTRA_FOCUS_WORKER_ID = "focus_worker_id"

    @Volatile private var lastEvalMs: Long = 0L

    private fun piFlags(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    } else {
        PendingIntent.FLAG_UPDATE_CURRENT
    }

    private fun daysSince(dateStr: String): Int {
        if (dateStr.isBlank()) return 0
        return runCatching {
            val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            val d = sdf.parse(dateStr) ?: return 0
            val diffMs = System.currentTimeMillis() - d.time
            (diffMs / (24L * 3600L * 1000L)).toInt().coerceAtLeast(0)
        }.getOrDefault(0)
    }

    private fun broadcastPi(context: Context, reqCode: Int, intent: Intent): PendingIntent =
        PendingIntent.getBroadcast(context.applicationContext, reqCode, intent, piFlags())

    private fun openAppPi(context: Context, reqCode: Int, extras: Intent.() -> Unit = {}): PendingIntent {
        val i = Intent(context.applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            extras()
        }
        return PendingIntent.getActivity(context.applicationContext, reqCode, i, piFlags())
    }

    fun evaluateAndNotify(context: Context, workers: List<FirebaseWorkerNode>) {
        if (!BuildConfig.IS_MASTER_APP) return
        val now = System.currentTimeMillis()
        if (now - lastEvalMs < 30_000L) return
        lastEvalMs = now

        val appCtx = context.applicationContext
        val fb = FirebaseSyncManager.get(appCtx)
        val store = AttendanceStore(appCtx)
        val companies = fb.getAllCompaniesInstant()
        val myDevId = fb.deviceId()
        val myProf = fb.getLocalProfile()
        val mySlug = fb.normalizeCompanySlug(myProf.companyName)

        // 1. Check Master-Self company switch signals first
        val mapperPrefs = appCtx.getSharedPreferences("auto_hajri_autonomous_mapper_v111", Context.MODE_PRIVATE)
        val dutyPrefs = appCtx.getSharedPreferences("auto_hajri_pro_prefs", Context.MODE_PRIVATE)
        val selfLat = dutyPrefs.getString("last_live_lat", null)?.toDoubleOrNull() ?: 0.0
        val selfLng = dutyPrefs.getString("last_live_lng", null)?.toDoubleOrNull() ?: 0.0

        var selfUnitMatch: CompanyEnterpriseProfile? = null
        if (selfLat > 1.0 && selfLng > 1.0) {
            selfUnitMatch = companies.firstOrNull { c ->
                c.companySlug != mySlug &&
                    c.lat > 1.0 && c.lng > 1.0 &&
                    store.calculateDistanceMeters(selfLat, selfLng, c.lat, c.lng) <= maxOf(160f, c.radiusMeters)
            }
        }
        if (selfUnitMatch != null) {
            val qKey = "self_unit_${selfUnitMatch.companySlug}"
            if (!MasterActionReceiver.isSnoozed(appCtx, qKey)) {
                val notifId = 9501
                val posPi = broadcastPi(appCtx, notifId * 10 + 1, Intent(appCtx, MasterActionReceiver::class.java).apply {
                    action = MasterActionReceiver.ACTION_SWITCH_MASTER_UNIT
                    putExtra(MasterActionReceiver.EXTRA_NOTIF_ID, notifId)
                    putExtra(MasterActionReceiver.EXTRA_TARGET_COMPANY, selfUnitMatch.companyName)
                    putExtra(MasterActionReceiver.EXTRA_LAT, selfUnitMatch.lat)
                    putExtra(MasterActionReceiver.EXTRA_LNG, selfUnitMatch.lng)
                    putExtra(MasterActionReceiver.EXTRA_RADIUS, selfUnitMatch.radiusMeters)
                    putExtra(MasterActionReceiver.EXTRA_QUESTION_KEY, qKey)
                })
                val negPi = broadcastPi(appCtx, notifId * 10 + 2, Intent(appCtx, MasterActionReceiver::class.java).apply {
                    action = MasterActionReceiver.ACTION_SNOOZE_QUESTION
                    putExtra(MasterActionReceiver.EXTRA_NOTIF_ID, notifId)
                    putExtra(MasterActionReceiver.EXTRA_QUESTION_KEY, qKey)
                })
                NotificationHelper.showMasterQuestionNotification(
                    context = appCtx,
                    notifId = notifId,
                    title = "🏭 Switched to ${selfUnitMatch.companyName}?",
                    message = "Aap abhi ${selfUnitMatch.companyName} ke geofence mein hain. Apna active unit aur self-hajri yahan switch karein? (Purane records safe rahenge)",
                    positiveLabel = "Switch Unit",
                    positivePi = posPi,
                    negativeLabel = "Just Visiting",
                    negativePi = negPi,
                    contentPi = openAppPi(appCtx, notifId)
                )
            }
        } else {
            val outDays = mapperPrefs.getInt("outside_work_days", 0)
            val outLat = mapperPrefs.getString("outside_work_lat", null)?.toDoubleOrNull() ?: 0.0
            val outLng = mapperPrefs.getString("outside_work_lng", null)?.toDoubleOrNull() ?: 0.0
            val outDistKm = mapperPrefs.getFloat("outside_work_dist_km", 0f)
            val hintName = mapperPrefs.getString("auto_discovered_company", "") ?: ""
            if (outDays >= 2 && outLat > 1.0 && outLng > 1.0) {
                val qKey = "self_outside_${String.format(Locale.US, "%.3f", outLat)}"
                if (!MasterActionReceiver.isSnoozed(appCtx, qKey)) {
                    val notifId = 9502
                    val openSwitchPi = openAppPi(appCtx, notifId) {
                        putExtra(EXTRA_OPEN_SWITCH_MY_COMPANY, true)
                        putExtra(EXTRA_SWITCH_LAT, outLat)
                        putExtra(EXTRA_SWITCH_LNG, outLng)
                        putExtra(EXTRA_SWITCH_NAME_HINT, hintName)
                    }
                    val negPi = broadcastPi(appCtx, notifId * 10 + 2, Intent(appCtx, MasterActionReceiver::class.java).apply {
                        action = MasterActionReceiver.ACTION_SNOOZE_QUESTION
                        putExtra(MasterActionReceiver.EXTRA_NOTIF_ID, notifId)
                        putExtra(MasterActionReceiver.EXTRA_QUESTION_KEY, qKey)
                    })
                    NotificationHelper.showMasterQuestionNotification(
                        context = appCtx,
                        notifId = notifId,
                        title = "🏭 Nayi Company Join Ki Hai?",
                        message = "Aap $outDays din se nayi jagah (${String.format(Locale.US, "%.1f", outDistKm)} km door) kaam kar rahe hain. Apna active company switch karein? (Purane records safe rahenge)",
                        positiveLabel = "Switch Company",
                        positivePi = openSwitchPi,
                        negativeLabel = "Ignore (7d)",
                        negativePi = negPi,
                        contentPi = openSwitchPi
                    )
                }
            }
        }

        // 2. Check Workers for unit moves, outside jobs, or 15+ day inactivity
        var firedWorkerNotifs = 0
        for (w in workers) {
            if (firedWorkerNotifs >= 3) break
            if (w.deviceId == myDevId || w.employmentStatus == "LEFT_COMPANY") continue

            val baseNotifId = 9600 + (abs(w.deviceId.hashCode()) % 300)
            val wSlug = fb.normalizeCompanySlug(w.companyName)

            // Case A: Worker active inside another registered unit
            val otherUnit = if (w.hasRealLiveGps && !w.insideZone && w.lastLat > 1.0 && w.lastLng > 1.0 &&
                (w.todayStatus == "WORKING" || w.shiftSteps >= 60)
            ) {
                companies.firstOrNull { c ->
                    c.companySlug != wSlug &&
                        c.lat > 1.0 && c.lng > 1.0 &&
                        store.calculateDistanceMeters(w.lastLat, w.lastLng, c.lat, c.lng) <= maxOf(160f, c.radiusMeters)
                }
            } else null

            if (otherUnit != null) {
                val qKey = "wk_unit_${w.deviceId}_${otherUnit.companySlug}"
                if (!MasterActionReceiver.isSnoozed(appCtx, qKey)) {
                    firedWorkerNotifs++
                    val posPi = broadcastPi(appCtx, baseNotifId * 10 + 1, Intent(appCtx, MasterActionReceiver::class.java).apply {
                        action = MasterActionReceiver.ACTION_MOVE_WORKER_UNIT
                        putExtra(MasterActionReceiver.EXTRA_NOTIF_ID, baseNotifId)
                        putExtra(MasterActionReceiver.EXTRA_DEVICE_ID, w.deviceId)
                        putExtra(MasterActionReceiver.EXTRA_WORKER_NAME, w.name)
                        putExtra(MasterActionReceiver.EXTRA_TARGET_COMPANY, otherUnit.companyName)
                        putExtra(MasterActionReceiver.EXTRA_QUESTION_KEY, qKey)
                    })
                    val negPi = broadcastPi(appCtx, baseNotifId * 10 + 2, Intent(appCtx, MasterActionReceiver::class.java).apply {
                        action = MasterActionReceiver.ACTION_SNOOZE_QUESTION
                        putExtra(MasterActionReceiver.EXTRA_NOTIF_ID, baseNotifId)
                        putExtra(MasterActionReceiver.EXTRA_DEVICE_ID, w.deviceId)
                        putExtra(MasterActionReceiver.EXTRA_QUESTION_KEY, qKey)
                    })
                    NotificationHelper.showMasterQuestionNotification(
                        context = appCtx,
                        notifId = baseNotifId,
                        title = "🔄 ${w.name} → ${otherUnit.companyName}?",
                        message = "${w.name} aaj ${otherUnit.companyName} mein active mila (${w.shiftSteps} steps). Kya usko ${otherUnit.companyName} mein move karein?",
                        positiveLabel = "Move Unit",
                        positivePi = posPi,
                        negativeLabel = "Keep Here",
                        negativePi = negPi,
                        contentPi = openAppPi(appCtx, baseNotifId) { putExtra(EXTRA_FOCUS_WORKER_ID, w.deviceId) }
                    )
                }
                continue
            }

            // Case B: Worker working at an outside company for 2+ days
            if (w.switchSignalType == "OUTSIDE_JOB" && w.switchSignalDays >= 2) {
                val qKey = "wk_out_${w.deviceId}"
                if (!MasterActionReceiver.isSnoozed(appCtx, qKey)) {
                    firedWorkerNotifs++
                    val distStr = String.format(Locale.US, "%.1f", w.switchSignalDistKm.coerceAtLeast(0.5f))
                    val posPi = broadcastPi(appCtx, baseNotifId * 10 + 3, Intent(appCtx, MasterActionReceiver::class.java).apply {
                        action = MasterActionReceiver.ACTION_ARCHIVE_WORKER
                        putExtra(MasterActionReceiver.EXTRA_NOTIF_ID, baseNotifId)
                        putExtra(MasterActionReceiver.EXTRA_DEVICE_ID, w.deviceId)
                        putExtra(MasterActionReceiver.EXTRA_WORKER_NAME, w.name)
                        putExtra(MasterActionReceiver.EXTRA_REASON, "OUTSIDE_JOB_${distStr}KM")
                        putExtra(MasterActionReceiver.EXTRA_QUESTION_KEY, qKey)
                    })
                    val negPi = broadcastPi(appCtx, baseNotifId * 10 + 4, Intent(appCtx, MasterActionReceiver::class.java).apply {
                        action = MasterActionReceiver.ACTION_SNOOZE_QUESTION
                        putExtra(MasterActionReceiver.EXTRA_NOTIF_ID, baseNotifId)
                        putExtra(MasterActionReceiver.EXTRA_DEVICE_ID, w.deviceId)
                        putExtra(MasterActionReceiver.EXTRA_QUESTION_KEY, qKey)
                    })
                    NotificationHelper.showMasterQuestionNotification(
                        context = appCtx,
                        notifId = baseNotifId,
                        title = "⚠️ ${w.name} Ne Company Chhod Di?",
                        message = "${w.name} ${w.switchSignalDays} din se nayi jagah ($distStr km door) kaam kar raha hai. Archive (Left) karein? Purani hajri safe rahegi.",
                        positiveLabel = "Archive (Left)",
                        positivePi = posPi,
                        negativeLabel = "Keep Active",
                        negativePi = negPi,
                        contentPi = openAppPi(appCtx, baseNotifId) { putExtra(EXTRA_FOCUS_WORKER_ID, w.deviceId) }
                    )
                }
                continue
            }

            // Case C: Inactive 15+ days
            val awayDays = daysSince(w.lastActiveDate)
            if (awayDays >= 15 && !w.insideZone) {
                val qKey = "wk_inactive_${w.deviceId}"
                if (!MasterActionReceiver.isSnoozed(appCtx, qKey)) {
                    firedWorkerNotifs++
                    val posPi = broadcastPi(appCtx, baseNotifId * 10 + 5, Intent(appCtx, MasterActionReceiver::class.java).apply {
                        action = MasterActionReceiver.ACTION_ARCHIVE_WORKER
                        putExtra(MasterActionReceiver.EXTRA_NOTIF_ID, baseNotifId)
                        putExtra(MasterActionReceiver.EXTRA_DEVICE_ID, w.deviceId)
                        putExtra(MasterActionReceiver.EXTRA_WORKER_NAME, w.name)
                        putExtra(MasterActionReceiver.EXTRA_REASON, "INACTIVE_${awayDays}D")
                        putExtra(MasterActionReceiver.EXTRA_QUESTION_KEY, qKey)
                    })
                    val negPi = broadcastPi(appCtx, baseNotifId * 10 + 6, Intent(appCtx, MasterActionReceiver::class.java).apply {
                        action = MasterActionReceiver.ACTION_SNOOZE_QUESTION
                        putExtra(MasterActionReceiver.EXTRA_NOTIF_ID, baseNotifId)
                        putExtra(MasterActionReceiver.EXTRA_DEVICE_ID, w.deviceId)
                        putExtra(MasterActionReceiver.EXTRA_QUESTION_KEY, qKey)
                    })
                    NotificationHelper.showMasterQuestionNotification(
                        context = appCtx,
                        notifId = baseNotifId,
                        title = "🕒 ${w.name} $awayDays Din Se Inactive Hai",
                        message = "${w.name} pichhle $awayDays din se factory nahi aaya. Left/Inactive mein daalein? Wapas aane par auto-active ho jayega.",
                        positiveLabel = "Archive (Left)",
                        positivePi = posPi,
                        negativeLabel = "Keep Active",
                        negativePi = negPi,
                        contentPi = openAppPi(appCtx, baseNotifId) { putExtra(EXTRA_FOCUS_WORKER_ID, w.deviceId) }
                    )
                }
            }
        }
    }
}
