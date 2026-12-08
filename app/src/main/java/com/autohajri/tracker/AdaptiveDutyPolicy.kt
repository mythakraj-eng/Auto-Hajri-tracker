package com.autohajri.tracker

/**
 * Pure, deterministic battery-aware polling policy for V11.5.
 * Drops GPS/sensor wake frequency when settled or >35 km away (Village Leave),
 * and tightens sampling only during gate approach and the 40-min shift commit window.
 */
object AdaptiveDutyPolicy {

    enum class DutyPowerMode {
        VILLAGE_DEEP_SLEEP,
        APPROACHING_GATE,
        COMMIT_WINDOW_HIGH_PRECISION,
        SETTLED_ON_FLOOR,
        OUTSIDE_IDLE
    }

    data class DutyCadence(
        val mode: DutyPowerMode,
        val intervalMinutes: Long,
        val allowHighAccuracyGps: Boolean
    )

    fun evaluate(
        distanceToCompanyMeters: Float,
        radiusMeters: Float,
        isCurrentlyWorking: Boolean,
        isInFinalCommitWindow: Boolean,
        isVillageLeaveActive: Boolean
    ): DutyCadence {
        if (isVillageLeaveActive || (distanceToCompanyMeters.isFinite() && distanceToCompanyMeters > 35_000f)) {
            return DutyCadence(DutyPowerMode.VILLAGE_DEEP_SLEEP, 60L, allowHighAccuracyGps = false)
        }
        if (isInFinalCommitWindow) {
            return DutyCadence(DutyPowerMode.COMMIT_WINDOW_HIGH_PRECISION, 3L, allowHighAccuracyGps = true)
        }
        if (isCurrentlyWorking && distanceToCompanyMeters <= radiusMeters + 60f) {
            return DutyCadence(DutyPowerMode.SETTLED_ON_FLOOR, 15L, allowHighAccuracyGps = false)
        }
        if (distanceToCompanyMeters.isFinite() && distanceToCompanyMeters <= 800f) {
            return DutyCadence(DutyPowerMode.APPROACHING_GATE, 2L, allowHighAccuracyGps = true)
        }
        return DutyCadence(DutyPowerMode.OUTSIDE_IDLE, 20L, allowHighAccuracyGps = false)
    }
}
