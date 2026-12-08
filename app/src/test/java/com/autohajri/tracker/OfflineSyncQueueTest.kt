package com.autohajri.tracker

import org.junit.Assert.assertEquals
import org.junit.Test

class OfflineSyncQueueTest {
    @Test fun backoffFollowsExponentialCurveAndCapsAt15Minutes() {
        assertEquals(30_000L, OfflineSyncQueue.computeBackoffMs(1))
        assertEquals(60_000L, OfflineSyncQueue.computeBackoffMs(2))
        assertEquals(120_000L, OfflineSyncQueue.computeBackoffMs(3))
        assertEquals(240_000L, OfflineSyncQueue.computeBackoffMs(4))
        assertEquals(480_000L, OfflineSyncQueue.computeBackoffMs(5))
        assertEquals(480_000L, OfflineSyncQueue.computeBackoffMs(10))
        assertEquals(30_000L, OfflineSyncQueue.computeBackoffMs(0))
    }
}
