package com.autohajri.tracker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveDutyPolicyTest {
    @Test fun villageLeaveEntersDeepSleep60Min() {
        val c = AdaptiveDutyPolicy.evaluate(
            distanceToCompanyMeters = 42_000f,
            radiusMeters = 150f,
            isCurrentlyWorking = false,
            isInFinalCommitWindow = false,
            isVillageLeaveActive = true
        )
        assertEquals(AdaptiveDutyPolicy.DutyPowerMode.VILLAGE_DEEP_SLEEP, c.mode)
        assertEquals(60L, c.intervalMinutes)
        assertFalse(c.allowHighAccuracyGps)
    }

    @Test fun commitWindowPrioritizesHighPrecision3Min() {
        val c = AdaptiveDutyPolicy.evaluate(
            distanceToCompanyMeters = 90f,
            radiusMeters = 150f,
            isCurrentlyWorking = true,
            isInFinalCommitWindow = true,
            isVillageLeaveActive = false
        )
        assertEquals(AdaptiveDutyPolicy.DutyPowerMode.COMMIT_WINDOW_HIGH_PRECISION, c.mode)
        assertEquals(3L, c.intervalMinutes)
        assertTrue(c.allowHighAccuracyGps)
    }

    @Test fun settledOnFloorDropsToLowPower15Min() {
        val c = AdaptiveDutyPolicy.evaluate(
            distanceToCompanyMeters = 80f,
            radiusMeters = 150f,
            isCurrentlyWorking = true,
            isInFinalCommitWindow = false,
            isVillageLeaveActive = false
        )
        assertEquals(AdaptiveDutyPolicy.DutyPowerMode.SETTLED_ON_FLOOR, c.mode)
        assertEquals(15L, c.intervalMinutes)
        assertFalse(c.allowHighAccuracyGps)
    }
}
