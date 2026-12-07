package com.autohajri.tracker

import androidx.appcompat.app.AppCompatActivity

/**
 * Worker flavor stub: ensures zero Master Executive UI code is compiled or shipped
 * inside the Worker APK, reducing APK size and Play Protect heuristic surface.
 */
object MasterDashboardFactory {
    @Suppress("UNUSED_PARAMETER")
    fun create(
        activity: AppCompatActivity,
        store: AttendanceStore,
        onSwitchToCalendarPopup: () -> Unit,
        onOpenGeofenceRules: () -> Unit,
        onLockGps: () -> Unit,
        onSetLatLng: () -> Unit,
        onOpenRoomGuard: () -> Unit,
        onRunHabitAiDiag: () -> Unit,
        onCheckOtaUpdate: () -> Unit
    ): MasterDashboardHost? = null
}
