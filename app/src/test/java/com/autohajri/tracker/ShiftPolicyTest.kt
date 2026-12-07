package com.autohajri.tracker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class ShiftPolicyTest {
    private fun at(hour: Int, minute: Int): Calendar = Calendar.getInstance().apply {
        set(2026, Calendar.JUNE, 15, hour, minute, 0)
        set(Calendar.MILLISECOND, 0)
    }

    @Test fun earlyMorningBefore0715BelongsToPreviousNight() {
        assertEquals("NIGHT" to "2026-06-14", ShiftPolicy.resolve(at(7, 14)))
    }

    @Test fun earlyArrival0715BelongsToCurrentDay() {
        assertEquals("DAY" to "2026-06-15", ShiftPolicy.resolve(at(7, 15)))
    }

    @Test fun dayShiftEndsBefore2000() {
        assertEquals("DAY" to "2026-06-15", ShiftPolicy.resolve(at(19, 59)))
    }

    @Test fun nightShiftStartsAt2000() {
        assertEquals("NIGHT" to "2026-06-15", ShiftPolicy.resolve(at(20, 0)))
    }

    @Test fun midnightBelongsToPreviousNightDutyDate() {
        assertEquals("NIGHT" to "2026-06-14", ShiftPolicy.resolve(at(0, 0)))
    }

    @Test fun indoorTinShedAccuracyWeightedDistanceAcceptsBoundaryDrift() {
        assertTrue(ShiftPolicy.isInsideDutyZone(180f, 60f, 150f, wifiAnchorMatched = false))
        assertFalse(ShiftPolicy.isInsideDutyZone(260f, 30f, 150f, wifiAnchorMatched = false))
    }

    @Test fun wifiAnchoredIndoorFixAcceptsCoarseAccuracyUpTo220m() {
        assertTrue(ShiftPolicy.isInsideDutyZone(220f, 180f, 150f, wifiAnchorMatched = true))
        assertFalse(ShiftPolicy.isInsideDutyZone(220f, 180f, 150f, wifiAnchorMatched = false))
    }

    @Test fun shortVisitUnder35MinutesWithClearExitTriggersReversal() {
        val entry = 1_000_000L
        val exit20MinsLater = entry + 20L * 60_000L
        val exit50MinsLater = entry + 50L * 60_000L
        assertTrue(ShiftPolicy.shouldRevertShortVisit(entry, exit20MinsLater, 420f, 150f))
        assertFalse(ShiftPolicy.shouldRevertShortVisit(entry, exit50MinsLater, 420f, 150f))
        assertFalse(ShiftPolicy.shouldRevertShortVisit(entry, exit20MinsLater, 200f, 150f))
    }

    @Test fun nonFiniteOrNegativeDistanceIsRejectedSafely() {
        assertEquals(Float.MAX_VALUE, ShiftPolicy.effectiveDistanceMeters(-5f, 20f), 0.01f)
        assertEquals(Float.MAX_VALUE, ShiftPolicy.effectiveDistanceMeters(Float.NaN, 20f), 0.01f)
        assertFalse(ShiftPolicy.isInsideDutyZone(Float.POSITIVE_INFINITY, 20f, 150f))
    }

    @Test fun zeroAccuracyOrZeroStayIsRejectedSafely() {
        assertFalse(ShiftPolicy.isInsideDutyZone(50f, 0f, 150f))
        assertFalse(ShiftPolicy.shouldRevertShortVisit(1_000_000L, 1_000_000L, 500f, 150f))
    }
}
