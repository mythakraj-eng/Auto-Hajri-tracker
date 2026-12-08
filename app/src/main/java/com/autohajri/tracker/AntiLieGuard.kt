package com.autohajri.tracker

import android.content.Context
import android.location.Location
import android.os.Build
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.max

/**
 * V12.0 Lean Anti-Lie Guard (4 Hard Anti-Cheat Systems — Zero Bloat, 100% Play Protect Clean):
 * 1. Live Foreground GPS + Mock-Location Blocker (blocks Fake GPS apps & remote punches > 200m).
 * 2. Open-Sky Escape Guard (ignores noisy indoor tin-roof drift acc > 18m; catches real outside escapes acc <= 18m & dist > 350m > 120m).
 * 3. Live Walking-Gate Cadence & Room-Sleep Blocker (blocks 0-step punches from bed inside a Company Room Pin).
 * 4. Monotonic Silicon Clock + Time-Tamper Lock (catches Android Settings clock forward-jumping via SystemClock.elapsedRealtime).
 */
object AntiLieGuard {

    private const val PREFS_NAME = "auto_hajri_v12_antilie"
    private const val KEY_IN_SHIFT_KEY = "in_shift_key"
    private const val KEY_IN_WALL_MS = "in_wall_ms"
    private const val KEY_IN_ELAPSED_MS = "in_elapsed_ms"
    private const val KEY_IN_BOOT_STEPS = "in_boot_steps"
    private const val KEY_ESCAPE_MINUTES = "escape_minutes"
    private const val KEY_LAST_ESCAPE_MS = "last_escape_ms"

    const val MAX_PUNCH_RADIUS_METERS = 200f
    const val INDOOR_GRACE_RADIUS_METERS = 260f
    const val OPEN_SKY_ESCAPE_MAX_ACC_METERS = 18f
    const val OPEN_SKY_ESCAPE_MIN_DIST_METERS = 350f
    const val MAX_ALLOWED_BREAK_MINUTES = 120
    const val REQUIRED_GATE_WALK_STEPS = 10
    const val MIN_SHIFT_STEPS_FOR_RESIDENT_OUT = 150
    const val MAX_CLOCK_TAMPER_SKEW_MS = 20L * 60_000L // 20 minutes tolerance
    const val MIN_PHYSICAL_SHIFT_MS = 10L * 3600_000L // 10 hours physical elapsed minimum

    data class LocationVerdict(
        val allowed: Boolean,
        val isMock: Boolean,
        val distanceMeters: Float,
        val accuracyMeters: Float,
        val reason: String
    )

    data class ClockVerdict(
        val allowed: Boolean,
        val tampered: Boolean,
        val physicalElapsedMinutes: Long,
        val reason: String
    )

    data class RoomSleepVerdict(
        val allowed: Boolean,
        val requiresLiveWalkingSteps: Boolean,
        val reason: String
    )

    data class PunchOutVerdict(
        val allowed: Boolean,
        val failureCode: String,
        val reason: String
    )

    fun isMockLocationProvider(location: Location): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                location.isMock
            } else {
                @Suppress("DEPRECATION")
                location.isFromMockProvider
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * System 1: Live Foreground GPS + Mock-Location Blocker.
     */
    fun verifyLocationForPunch(
        distanceMeters: Float,
        accuracyMeters: Float,
        isMock: Boolean,
        configuredRadiusMeters: Float = MAX_PUNCH_RADIUS_METERS
    ): LocationVerdict {
        if (isMock) {
            return LocationVerdict(
                allowed = false,
                isMock = true,
                distanceMeters = distanceMeters,
                accuracyMeters = accuracyMeters,
                reason = "Fake GPS / Mock Location detected — punch blocked"
            )
        }
        if (!distanceMeters.isFinite() || !accuracyMeters.isFinite() || accuracyMeters <= 0f) {
            return LocationVerdict(
                allowed = false,
                isMock = false,
                distanceMeters = distanceMeters,
                accuracyMeters = accuracyMeters,
                reason = "Waiting for valid GPS fix"
            )
        }
        val baseRadius = max(MAX_PUNCH_RADIUS_METERS, configuredRadiusMeters)
        val effectiveLimit = if (accuracyMeters in 25f..65f) {
            max(INDOOR_GRACE_RADIUS_METERS, baseRadius + 40f)
        } else {
            baseRadius
        }
        if (accuracyMeters > 120f) {
            return LocationVerdict(
                allowed = false,
                isMock = false,
                distanceMeters = distanceMeters,
                accuracyMeters = accuracyMeters,
                reason = "GPS signal weak (±${accuracyMeters.toInt()}m) — step near gate/window"
            )
        }
        if (distanceMeters > effectiveLimit) {
            return LocationVerdict(
                allowed = false,
                isMock = false,
                distanceMeters = distanceMeters,
                accuracyMeters = accuracyMeters,
                reason = "Outside factory (${distanceMeters.toInt()}m away, max ${effectiveLimit.toInt()}m)"
            )
        }
        return LocationVerdict(
            allowed = true,
            isMock = false,
            distanceMeters = distanceMeters,
            accuracyMeters = accuracyMeters,
            reason = "Verified inside factory (${distanceMeters.toInt()}m · ±${accuracyMeters.toInt()}m)"
        )
    }

    /**
     * System 2: Open-Sky Escape Guard.
     * Ignores noisy indoor tin-roof GPS drift (accuracy > 18m).
     * Only penalizes clear open-sky satellite GPS (accuracy <= 18m) > 350m away from factory.
     */
    fun isClearOpenSkyEscape(distanceMeters: Float, accuracyMeters: Float): Boolean {
        return distanceMeters.isFinite() &&
            accuracyMeters.isFinite() &&
            accuracyMeters > 0f &&
            accuracyMeters <= OPEN_SKY_ESCAPE_MAX_ACC_METERS &&
            distanceMeters >= OPEN_SKY_ESCAPE_MIN_DIST_METERS
    }

    fun observeBackgroundLocationForEscape(
        context: Context,
        shiftKey: String,
        distanceMeters: Float,
        accuracyMeters: Float,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val activeShift = prefs.getString(KEY_IN_SHIFT_KEY, "") ?: ""
        if (activeShift != shiftKey) return 0

        if (!isClearOpenSkyEscape(distanceMeters, accuracyMeters)) {
            return prefs.getInt(KEY_ESCAPE_MINUTES, 0)
        }

        val prevEscapeMs = prefs.getLong(KEY_LAST_ESCAPE_MS, 0L)
        val prevMinutes = prefs.getInt(KEY_ESCAPE_MINUTES, 0)
        val addedMinutes = if (prevEscapeMs > 0L && nowMs > prevEscapeMs) {
            ((nowMs - prevEscapeMs) / 60_000L).toInt().coerceIn(1, 30)
        } else {
            5
        }
        val total = prevMinutes + addedMinutes
        prefs.edit()
            .putInt(KEY_ESCAPE_MINUTES, total)
            .putLong(KEY_LAST_ESCAPE_MS, nowMs)
            .apply()
        return total
    }

    fun getEscapeMinutes(context: Context, shiftKey: String): Int {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val activeShift = prefs.getString(KEY_IN_SHIFT_KEY, "") ?: ""
        if (activeShift != shiftKey) return 0
        return prefs.getInt(KEY_ESCAPE_MINUTES, 0)
    }

    /**
     * System 3: Live Walking-Gate Cadence & Room-Sleep Blocker.
     */
    fun verifyRoomSleepGuard(
        isRoomResidentOrNearRoomPin: Boolean,
        isPunchOut: Boolean,
        livePopupSteps: Int,
        cumulativeShiftSteps: Int
    ): RoomSleepVerdict {
        if (!isRoomResidentOrNearRoomPin) {
            return RoomSleepVerdict(
                allowed = true,
                requiresLiveWalkingSteps = false,
                reason = "Machine floor verified"
            )
        }
        if (livePopupSteps >= REQUIRED_GATE_WALK_STEPS) {
            return RoomSleepVerdict(
                allowed = true,
                requiresLiveWalkingSteps = true,
                reason = "Gate walking cadence verified ($livePopupSteps steps)"
            )
        }
        if (isPunchOut && cumulativeShiftSteps >= MIN_SHIFT_STEPS_FOR_RESIDENT_OUT) {
            return RoomSleepVerdict(
                allowed = true,
                requiresLiveWalkingSteps = false,
                reason = "Full shift floor steps verified ($cumulativeShiftSteps steps)"
            )
        }
        return RoomSleepVerdict(
            allowed = false,
            requiresLiveWalkingSteps = true,
            reason = "Room-Sleep Guard: walk $REQUIRED_GATE_WALK_STEPS steps toward machine gate ($livePopupSteps/$REQUIRED_GATE_WALK_STEPS)"
        )
    }

    /**
     * System 4: Monotonic Silicon Clock + Time-Tamper Lock.
     */
    fun recordPunchInClock(
        context: Context,
        shiftKey: String,
        wallClockMs: Long = System.currentTimeMillis(),
        elapsedRealtimeMs: Long = SystemClock.elapsedRealtime(),
        bootSteps: Int = 0
    ) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_IN_SHIFT_KEY, shiftKey)
            .putLong(KEY_IN_WALL_MS, wallClockMs)
            .putLong(KEY_IN_ELAPSED_MS, elapsedRealtimeMs)
            .putInt(KEY_IN_BOOT_STEPS, bootSteps)
            .putInt(KEY_ESCAPE_MINUTES, 0)
            .putLong(KEY_LAST_ESCAPE_MS, 0L)
            .apply()
    }

    fun clearPunchClock(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_IN_SHIFT_KEY)
            .remove(KEY_IN_WALL_MS)
            .remove(KEY_IN_ELAPSED_MS)
            .remove(KEY_IN_BOOT_STEPS)
            .putInt(KEY_ESCAPE_MINUTES, 0)
            .putLong(KEY_LAST_ESCAPE_MS, 0L)
            .apply()
    }

    fun getPunchInBootSteps(context: Context, shiftKey: String): Int {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if ((prefs.getString(KEY_IN_SHIFT_KEY, "") ?: "") != shiftKey) return 0
        return prefs.getInt(KEY_IN_BOOT_STEPS, 0)
    }

    fun verifyClockIntegrity(
        inWallMs: Long,
        inElapsedMs: Long,
        nowWallMs: Long,
        nowElapsedMs: Long,
        inOfficialFinalWindow: Boolean
    ): ClockVerdict {
        if (inWallMs <= 0L) {
            return ClockVerdict(
                allowed = inOfficialFinalWindow,
                tampered = false,
                physicalElapsedMinutes = 0L,
                reason = if (inOfficialFinalWindow) "Final shift window verified" else "Shift has not reached final 40m window"
            )
        }
        val wallDeltaMs = nowWallMs - inWallMs
        val phoneRebooted = inElapsedMs > 0L && nowElapsedMs < inElapsedMs
        val physicalElapsedMs = if (inElapsedMs > 0L && !phoneRebooted) {
            nowElapsedMs - inElapsedMs
        } else {
            wallDeltaMs.coerceAtLeast(0L)
        }
        val physicalMinutes = physicalElapsedMs / 60_000L

        if (!phoneRebooted && inElapsedMs > 0L) {
            val forwardSkewMs = wallDeltaMs - physicalElapsedMs
            if (forwardSkewMs > MAX_CLOCK_TAMPER_SKEW_MS || abs(wallDeltaMs - physicalElapsedMs) > 45L * 60_000L) {
                return ClockVerdict(
                    allowed = false,
                    tampered = true,
                    physicalElapsedMinutes = physicalMinutes,
                    reason = "Phone clock was changed manually (+${forwardSkewMs / 60_000L}m skew) — reset automatic network time"
                )
            }
        }

        val durationOk = physicalElapsedMs >= MIN_PHYSICAL_SHIFT_MS || (inOfficialFinalWindow && physicalElapsedMs >= 6L * 3600_000L)
        if (!durationOk) {
            val hrs = physicalMinutes / 60L
            val mins = physicalMinutes % 60L
            return ClockVerdict(
                allowed = false,
                tampered = false,
                physicalElapsedMinutes = physicalMinutes,
                reason = "Shift too short (${hrs}h ${mins}m elapsed) — TAP OUT opens in final 40 minutes"
            )
        }

        return ClockVerdict(
            allowed = true,
            tampered = false,
            physicalElapsedMinutes = physicalMinutes,
            reason = "Monotonic clock verified (${physicalMinutes / 60L}h ${physicalMinutes % 60L}m)"
        )
    }

    fun evaluatePunchOut(
        context: Context,
        shiftKey: String,
        distanceMeters: Float,
        accuracyMeters: Float,
        isMock: Boolean,
        configuredRadiusMeters: Float,
        isRoomResidentOrNearRoomPin: Boolean,
        livePopupSteps: Int,
        cumulativeShiftSteps: Int,
        inOfficialFinalWindow: Boolean,
        nowWallMs: Long = System.currentTimeMillis(),
        nowElapsedMs: Long = SystemClock.elapsedRealtime()
    ): PunchOutVerdict {
        val locVerdict = verifyLocationForPunch(distanceMeters, accuracyMeters, isMock, configuredRadiusMeters)
        if (!locVerdict.allowed) {
            return PunchOutVerdict(false, if (locVerdict.isMock) "MOCK_GPS" else "OUTSIDE_ZONE", locVerdict.reason)
        }

        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val sameShift = (prefs.getString(KEY_IN_SHIFT_KEY, "") ?: "") == shiftKey
        val inWall = if (sameShift) prefs.getLong(KEY_IN_WALL_MS, 0L) else 0L
        val inElapsed = if (sameShift) prefs.getLong(KEY_IN_ELAPSED_MS, 0L) else 0L

        val clockVerdict = verifyClockIntegrity(inWall, inElapsed, nowWallMs, nowElapsedMs, inOfficialFinalWindow)
        if (!clockVerdict.allowed) {
            return PunchOutVerdict(false, if (clockVerdict.tampered) "TIME_TAMPER" else "TOO_EARLY", clockVerdict.reason)
        }

        val escapeMins = getEscapeMinutes(context, shiftKey)
        if (escapeMins > MAX_ALLOWED_BREAK_MINUTES) {
            return PunchOutVerdict(
                false,
                "UNAUTHORIZED_ESCAPE",
                "Open-Sky Escape Guard: phone was >350m outside factory for ${escapeMins}m (max ${MAX_ALLOWED_BREAK_MINUTES}m break)"
            )
        }

        val roomVerdict = verifyRoomSleepGuard(
            isRoomResidentOrNearRoomPin = isRoomResidentOrNearRoomPin,
            isPunchOut = true,
            livePopupSteps = livePopupSteps,
            cumulativeShiftSteps = cumulativeShiftSteps
        )
        if (!roomVerdict.allowed) {
            return PunchOutVerdict(false, "ROOM_SLEEP_BLOCKED", roomVerdict.reason)
        }

        return PunchOutVerdict(true, "OK", "All 4 Anti-Lie checks passed")
    }
}
