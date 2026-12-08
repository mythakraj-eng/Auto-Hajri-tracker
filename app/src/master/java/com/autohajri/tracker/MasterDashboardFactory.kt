package com.autohajri.tracker

import androidx.appcompat.app.AppCompatActivity

object MasterDashboardFactory {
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
    ): MasterDashboardHost? = MasterExecutiveDashboard(
        activity = activity,
        store = store,
        onSwitchToCalendarPopup = onSwitchToCalendarPopup,
        onOpenGeofenceRules = onOpenGeofenceRules,
        onLockGps = onLockGps,
        onSetLatLng = onSetLatLng,
        onOpenRoomGuard = onOpenRoomGuard,
        onRunHabitAiDiag = onRunHabitAiDiag,
        onCheckOtaUpdate = onCheckOtaUpdate
    )
}
