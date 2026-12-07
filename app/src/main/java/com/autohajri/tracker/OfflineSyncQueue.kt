package com.autohajri.tracker

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.Closeable
import kotlin.math.min

/**
 * Persistent SQLite FIFO queue for offline/failed Firebase RTDB & Firestore writes.
 * Coalesces repeated mutations to the same resource via `dedupe_key` so only the
 * latest state is transmitted once connectivity returns inside factory sheds.
 */
class OfflineSyncQueue(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    "auto_hajri_sync_queue.db",
    null,
    DATABASE_VERSION
), Closeable {

    data class QueuedMutation(
        val id: Long,
        val method: String,
        val url: String,
        val body: String?,
        val dedupeKey: String,
        val createdAtMs: Long,
        val attemptCount: Int,
        val nextRetryMs: Long
    )

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE pending_mutations (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "method TEXT NOT NULL," +
                "url TEXT NOT NULL," +
                "body TEXT," +
                "dedupe_key TEXT NOT NULL UNIQUE," +
                "created_at_ms INTEGER NOT NULL," +
                "attempt_count INTEGER NOT NULL DEFAULT 0," +
                "next_retry_ms INTEGER NOT NULL DEFAULT 0)"
        )
        db.execSQL("CREATE INDEX idx_pending_retry ON pending_mutations(next_retry_ms, id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 1) {
            onCreate(db)
        }
    }

    @Synchronized
    fun enqueueOrReplace(
        method: String,
        url: String,
        body: String?,
        dedupeKey: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val cleanKey = dedupeKey.ifBlank { "$method:$url" }.take(240)
        val values = ContentValues().apply {
            put("method", method)
            put("url", url)
            put("body", body)
            put("dedupe_key", cleanKey)
            put("created_at_ms", nowMs)
            put("attempt_count", 0)
            put("next_retry_ms", nowMs)
        }
        writableDatabase.insertWithOnConflict(
            "pending_mutations",
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    @Synchronized
    fun fetchDueBatch(nowMs: Long = System.currentTimeMillis(), limit: Int = 25): List<QueuedMutation> {
        val list = mutableListOf<QueuedMutation>()
        val cursor = readableDatabase.query(
            "pending_mutations",
            arrayOf("id", "method", "url", "body", "dedupe_key", "created_at_ms", "attempt_count", "next_retry_ms"),
            "next_retry_ms <= ?",
            arrayOf(nowMs.toString()),
            null,
            null,
            "id ASC",
            limit.toString()
        )
        try {
            while (cursor.moveToNext()) {
                list.add(
                    QueuedMutation(
                        id = cursor.getLong(0),
                        method = cursor.getString(1) ?: "PUT",
                        url = cursor.getString(2) ?: "",
                        body = if (cursor.isNull(3)) null else cursor.getString(3),
                        dedupeKey = cursor.getString(4) ?: "",
                        createdAtMs = cursor.getLong(5),
                        attemptCount = cursor.getInt(6),
                        nextRetryMs = cursor.getLong(7)
                    )
                )
            }
        } finally {
            cursor.close()
        }
        return list
    }

    @Synchronized
    fun markSucceeded(id: Long) {
        writableDatabase.delete("pending_mutations", "id = ?", arrayOf(id.toString()))
    }

    @Synchronized
    fun markFailed(
        id: Long,
        currentAttemptCount: Int,
        httpCode: Int,
        nowMs: Long = System.currentTimeMillis()
    ) {
        // Drop permanent client errors (400/404) or exhausted retries (>20) so poison items never stall the queue.
        if (httpCode in 400..499 && httpCode != 429) {
            writableDatabase.delete("pending_mutations", "id = ?", arrayOf(id.toString()))
            return
        }
        val nextAttempt = currentAttemptCount + 1
        if (nextAttempt > MAX_RETRIES) {
            writableDatabase.delete("pending_mutations", "id = ?", arrayOf(id.toString()))
            return
        }
        val delayMs = computeBackoffMs(nextAttempt)
        val values = ContentValues().apply {
            put("attempt_count", nextAttempt)
            put("next_retry_ms", nowMs + delayMs)
        }
        writableDatabase.update("pending_mutations", values, "id = ?", arrayOf(id.toString()))
    }

    @Synchronized
    fun pendingCount(): Int {
        val cursor = readableDatabase.rawQuery("SELECT COUNT(*) FROM pending_mutations", null)
        return try {
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        } finally {
            cursor.close()
        }
    }

    companion object {
        private const val DATABASE_VERSION = 1
        private const val MAX_RETRIES = 20

        fun computeBackoffMs(attempt: Int): Long {
            val clamped = attempt.coerceIn(1, 5)
            // 30s -> 60s -> 120s -> 240s -> 480s (capped at 15 min)
            return min(15 * 60_000L, 15_000L * (1L shl clamped))
        }
    }
}
