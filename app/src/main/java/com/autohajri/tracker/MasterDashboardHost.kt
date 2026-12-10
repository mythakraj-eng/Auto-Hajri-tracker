package com.autohajri.tracker

import android.view.View

/**
 * Flavor-neutral contract for the Master Executive Dashboard.
 * Worker flavor provides a zero-overhead no-op implementation; Master flavor
 * provides the full 6-screen Executive Command Center.
 */
interface MasterDashboardHost {
    fun buildRootView(): View
    fun renderCurrentTab(preserveScroll: Boolean = true)
    fun syncInMemoryWorkersAndRender()
    fun refreshActiveScreen() {
        syncInMemoryWorkersAndRender()
    }
    fun handleBackPress(): Boolean = false
    fun onDestroy() {}
}
