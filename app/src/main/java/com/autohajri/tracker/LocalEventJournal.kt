package com.autohajri.tracker

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.Closeable

/**
 * Small append-only local journal for geofence evidence and decisions.
 * Implements Closeable so Kotlin's .use { } works on all Android SDK levels (API 24-34).
 */
class LocalEventJournal(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    "auto_hajri_events.db",
    null,
    DATABASE_VERSION
), Closeable {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE events (" +
                "event_id TEXT PRIMARY KEY NOT NULL," +
                "event_type TEXT NOT NULL," +
                "event_time_ms INTEGER NOT NULL," +
                "distance_m REAL," +
                "accuracy_m REAL," +
                "outcome TEXT NOT NULL," +
                "detail TEXT NOT NULL)"
        )
        db.execSQL("CREATE INDEX index_events_time ON events(event_time_ms)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
    }

    @Synchronized
    fun append(
        eventId: String,
        eventType: String,
        eventTimeMs: Long,
        distanceMeters: Float?,
        accuracyMeters: Float?,
        outcome: String,
        detail: String
    ): Boolean {
        val values = ContentValues().apply {
            put("event_id", eventId)
            put("event_type", eventType)
            put("event_time_ms", eventTimeMs)
            if (distanceMeters != null) put("distance_m", distanceMeters)
            if (accuracyMeters != null) put("accuracy_m", accuracyMeters)
            put("outcome", outcome)
            put("detail", detail.take(500))
        }
        val rowId = writableDatabase.insertWithOnConflict(
            "events", null, values, SQLiteDatabase.CONFLICT_IGNORE
        )
        return rowId != -1L
    }

    /**
     * Upgrade 6: Retroactive Journal Self-Healing Query.
     * Looks for the earliest valid in-zone entry timestamp inside [windowStartMs, nowMs]
     * such that NO confirmed EXIT or OUTSIDE_ZONE event occurred after that entry.
     */
    fun findUnbrokenInZoneEntrySince(windowStartMs: Long, radiusMeters: Float): Long? {
        val cursor = readableDatabase.query(
            "events",
            arrayOf("event_type", "event_time_ms", "distance_m", "outcome"),
            "event_time_ms >= ?",
            arrayOf(windowStartMs.toString()),
            null,
            null,
            "event_time_ms ASC"
        )
        var earliestUnbrokenEntry: Long? = null
        try {
            while (cursor.moveToNext()) {
                val type = cursor.getString(0) ?: ""
                val timeMs = cursor.getLong(1)
                val dist = if (cursor.isNull(2)) null else cursor.getFloat(2)
                val outcome = cursor.getString(3) ?: ""

                val isInsideEvidence = (outcome == "EVIDENCE_VALID" || outcome == "INSIDE_ZONE") &&
                    (dist == null || dist <= radiusMeters + 60f)
                val isConfirmedExit = (type == "EXIT" && dist != null && dist > radiusMeters + 80f) ||
                    outcome == "OUTSIDE_ZONE"

                if (isInsideEvidence && earliestUnbrokenEntry == null) {
                    earliestUnbrokenEntry = timeMs
                } else if (isConfirmedExit) {
                    earliestUnbrokenEntry = null
                }
            }
        } finally {
            cursor.close()
        }
        return earliestUnbrokenEntry
    }

    companion object {
        private const val DATABASE_VERSION = 1
    }
}
