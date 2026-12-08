package com.autohajri.tracker

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.max

/** Pure, deterministic shift/date and V8 spatial-math policy shared by geofence and recovery paths. */
object ShiftPolicy {
    /**
     * Preserves the V4-V8 duty rules:
     * 07:15–19:59 => current date DAY; 20:00–23:59 => current date NIGHT;
     * 00:00–07:14 => previous date NIGHT.
     */
    fun resolve(calendar: Calendar): Pair<String, String> {
        val totalMinutes = calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
        return when {
            totalMinutes in (7 * 60 + 15) until (20 * 60) -> "DAY" to formatDate(calendar)
            totalMinutes >= 20 * 60 -> "NIGHT" to formatDate(calendar)
            else -> {
                val yesterday = (calendar.clone() as Calendar).apply {
                    add(Calendar.DAY_OF_MONTH, -1)
                }
                "NIGHT" to formatDate(yesterday)
            }
        }
    }

    /**
     * Upgrade 1 & 5: Accuracy-Weighted Indoor Tin-Shed Effective Distance.
     * Under metal factory roofs, GPS accuracy widens (e.g., 55m-160m) and raw center points
     * bounce slightly outside the 150m perimeter. We subtract 65% of the horizontal accuracy
     * uncertainty radius (and allow up to 220m accuracy when the plant Wi-Fi BSSID anchor matches).
     */
    fun effectiveDistanceMeters(
        rawDistanceMeters: Float,
        accuracyMeters: Float,
        wifiAnchorMatched: Boolean = false
    ): Float {
        if (!rawDistanceMeters.isFinite() || rawDistanceMeters < 0f) return Float.MAX_VALUE
        val safeAcc = if (accuracyMeters.isFinite() && accuracyMeters > 0f) accuracyMeters else 0f
        val weight = if (wifiAnchorMatched) 0.85f else 0.65f
        val allowance = (safeAcc * weight).coerceAtMost(if (wifiAnchorMatched) 130f else 85f)
        return max(0f, rawDistanceMeters - allowance)
    }

    fun isInsideDutyZone(
        rawDistanceMeters: Float,
        accuracyMeters: Float,
        radiusMeters: Float,
        wifiAnchorMatched: Boolean = false
    ): Boolean {
        val maxAllowedAccuracy = if (wifiAnchorMatched) 220f else 150f
        if (accuracyMeters <= 0f || accuracyMeters > maxAllowedAccuracy) return false
        return effectiveDistanceMeters(rawDistanceMeters, accuracyMeters, wifiAnchorMatched) <= radiusMeters
    }

    /**
     * Upgrade 7: Short-Visit Reversal Eligibility (< 35 minutes stay and confirmed > 350m exit).
     */
    fun shouldRevertShortVisit(
        entryEpochMs: Long,
        exitEpochMs: Long,
        rawExitDistanceMeters: Float,
        radiusMeters: Float
    ): Boolean {
        if (entryEpochMs <= 0L || exitEpochMs <= entryEpochMs) return false
        val stayMinutes = (exitEpochMs - entryEpochMs) / 60_000L
        val clearExitThreshold = max(350f, radiusMeters * 2.2f)
        return stayMinutes in 1L..34L && rawExitDistanceMeters >= clearExitThreshold
    }

    private fun formatDate(calendar: Calendar): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(calendar.time)
}
