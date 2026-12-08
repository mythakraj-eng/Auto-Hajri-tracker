package com.autohajri.tracker

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AntiLieGuardTest {

    @Test
    fun mockGpsIsAlwaysBlocked() {
        val verdict = AntiLieGuard.verifyLocationForPunch(
            distanceMeters = 15f,
            accuracyMeters = 8f,
            isMock = true,
            configuredRadiusMeters = 150f
        )
        assertFalse(verdict.allowed)
        assertTrue(verdict.isMock)
    }

    @Test
    fun remoteLocationOutside200mIsBlocked() {
        val verdict = AntiLieGuard.verifyLocationForPunch(
            distanceMeters = 420f,
            accuracyMeters = 12f,
            isMock = false,
            configuredRadiusMeters = 150f
        )
        assertFalse(verdict.allowed)
    }

    @Test
    fun insideFactoryWithIndoorAccuracyGraceIsAllowed() {
        val verdict = AntiLieGuard.verifyLocationForPunch(
            distanceMeters = 225f,
            accuracyMeters = 40f,
            isMock = false,
            configuredRadiusMeters = 150f
        )
        assertTrue(verdict.allowed)
    }

    @Test
    fun indoorTinRoofBounceIsIgnoredByOpenSkyEscapeGuard() {
        // Poor accuracy (55m) under metal roof is NOT treated as open-sky escape
        assertFalse(AntiLieGuard.isClearOpenSkyEscape(distanceMeters = 400f, accuracyMeters = 55f))
        // Crisp open-sky satellite GPS (12m) > 350m away IS flagged as real escape
        assertTrue(AntiLieGuard.isClearOpenSkyEscape(distanceMeters = 420f, accuracyMeters = 12f))
    }

    @Test
    fun roomResidentWithZeroStepsCannotPunchFromBed() {
        val blocked = AntiLieGuard.verifyRoomSleepGuard(
            isRoomResidentOrNearRoomPin = true,
            isPunchOut = false,
            livePopupSteps = 0,
            cumulativeShiftSteps = 0
        )
        assertFalse(blocked.allowed)

        val allowedAfterWalk = AntiLieGuard.verifyRoomSleepGuard(
            isRoomResidentOrNearRoomPin = true,
            isPunchOut = false,
            livePopupSteps = 12,
            cumulativeShiftSteps = 12
        )
        assertTrue(allowedAfterWalk.allowed)
    }

    @Test
    fun manualPhoneClockForwardJumpIsBlocked() {
        val inWall = 1_700_000_000_000L
        val inElapsed = 10_000_000L
        // Worker jumped wall clock forward by 8 hours while only 2 hours physically elapsed
        val nowWall = inWall + (11L * 3600_000L)
        val nowElapsed = inElapsed + (2L * 3600_000L)
        val verdict = AntiLieGuard.verifyClockIntegrity(
            inWallMs = inWall,
            inElapsedMs = inElapsed,
            nowWallMs = nowWall,
            nowElapsedMs = nowElapsed,
            inOfficialFinalWindow = true
        )
        assertFalse(verdict.allowed)
        assertTrue(verdict.tampered)
    }

    @Test
    fun honestElevenHourShiftPassesMonotonicClockCheck() {
        val inWall = 1_700_000_000_000L
        val inElapsed = 10_000_000L
        val elevenHoursMs = 11L * 3600_000L
        val verdict = AntiLieGuard.verifyClockIntegrity(
            inWallMs = inWall,
            inElapsedMs = inElapsed,
            nowWallMs = inWall + elevenHoursMs,
            nowElapsedMs = inElapsed + elevenHoursMs,
            inOfficialFinalWindow = true
        )
        assertTrue(verdict.allowed)
        assertFalse(verdict.tampered)
    }
}
