package com.autohajri.tracker

import android.content.Context

/**
 * Local-first sync coordinator.
 * Keeps SQLite authoritative on-device without requiring external Firebase SDK dependencies.
 */
class FirebaseSyncManager private constructor(context: Context) {
    private val appContext = context.applicationContext

    fun isConfigured(): Boolean = false

    fun syncProfile(name: String, phone: String) {
        // Stored locally in SharedPreferences ("auto_hajri_profile")
    }

    fun syncRecord(record: HajriRecord) {
        // Stored locally in SQLite ("auto_hajri_attendance.db")
    }

    fun syncAllLocalRecords() {
        // No-op in local-first mode
    }

    fun startRealtimeListener() {
        // No-op in local-first mode
    }

    fun stopRealtimeListener() {
        // No-op in local-first mode
    }

    companion object {
        @Volatile private var instance: FirebaseSyncManager? = null
        fun get(context: Context): FirebaseSyncManager = instance ?: synchronized(this) {
            instance ?: FirebaseSyncManager(context).also { instance = it }
        }
    }
}
