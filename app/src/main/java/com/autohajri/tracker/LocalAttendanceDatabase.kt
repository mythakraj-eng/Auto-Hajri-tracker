package com.autohajri.tracker

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import org.json.JSONObject
import java.io.Closeable

/** Device-local attendance database. No network access or cloud dependency. */
class LocalAttendanceDatabase(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    "auto_hajri_attendance.db",
    null,
    DATABASE_VERSION
), Closeable {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE attendance_records (" +
                "duty_date TEXT PRIMARY KEY NOT NULL," +
                "day_marked INTEGER NOT NULL DEFAULT 0," +
                "day_time TEXT NOT NULL DEFAULT ''," +
                "night_marked INTEGER NOT NULL DEFAULT 0," +
                "night_time TEXT NOT NULL DEFAULT ''," +
                "status TEXT NOT NULL," +
                "note TEXT NOT NULL DEFAULT '')"
        )
        db.execSQL("CREATE INDEX index_attendance_status ON attendance_records(status)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
    }

    @Synchronized
    fun migrateLegacyJsonIfNeeded(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(
            "auto_hajri_pro_prefs", Context.MODE_PRIVATE
        )
        if (prefs.getBoolean("v5_sqlite_migrated", false)) return
        val raw = prefs.getString("records_json", "{}") ?: "{}"
        try {
            val root = JSONObject(raw)
            val db = writableDatabase
            db.beginTransaction()
            try {
                val keys = root.keys()
                while (keys.hasNext()) {
                    val date = keys.next()
                    val obj = root.optJSONObject(date) ?: continue
                    val values = ContentValues().apply {
                        put("duty_date", date)
                        put("day_marked", if (obj.optBoolean("dayMarked")) 1 else 0)
                        put("day_time", obj.optString("dayTime", ""))
                        put("night_marked", if (obj.optBoolean("nightMarked")) 1 else 0)
                        put("night_time", obj.optString("nightTime", ""))
                        put("status", obj.optString("status", "UNKNOWN"))
                        put("note", obj.optString("note", ""))
                    }
                    db.insertWithOnConflict(
                        "attendance_records", null, values, SQLiteDatabase.CONFLICT_IGNORE
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            check(prefs.edit().putBoolean("v5_sqlite_migrated", true).commit())
        } catch (e: Exception) {
            prefs.edit().putString("v5_migration_error", e.javaClass.simpleName).commit()
            Log.e(TAG, "Legacy attendance migration failed; source JSON retained", e)
        }
    }

    @Synchronized
    fun save(record: HajriRecord) {
        val values = ContentValues().apply {
            put("duty_date", record.date)
            put("day_marked", if (record.dayMarked) 1 else 0)
            put("day_time", record.dayTime)
            put("night_marked", if (record.nightMarked) 1 else 0)
            put("night_time", record.nightTime)
            put("status", record.status)
            put("note", record.note)
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            val result = db.insertWithOnConflict(
                "attendance_records", null, values, SQLiteDatabase.CONFLICT_REPLACE
            )
            check(result != -1L) { "Attendance database write failed" }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun delete(date: String) {
        writableDatabase.delete("attendance_records", "duty_date = ?", arrayOf(date))
    }

    fun get(date: String): HajriRecord? {
        val cursor = readableDatabase.query(
            "attendance_records",
            arrayOf("duty_date", "day_marked", "day_time", "night_marked", "night_time", "status", "note"),
            "duty_date = ?", arrayOf(date), null, null, null
        )
        try {
            if (!cursor.moveToFirst()) return null
            return HajriRecord(
                date = cursor.getString(0),
                dayMarked = cursor.getInt(1) == 1,
                dayTime = cursor.getString(2),
                nightMarked = cursor.getInt(3) == 1,
                nightTime = cursor.getString(4),
                status = cursor.getString(5),
                note = cursor.getString(6)
            )
        } finally {
            cursor.close()
        }
    }

    fun getMonth(yearMonthPrefix: String): Map<String, HajriRecord> {
        val result = linkedMapOf<String, HajriRecord>()
        val cursor = readableDatabase.query(
            "attendance_records",
            arrayOf("duty_date", "day_marked", "day_time", "night_marked", "night_time", "status", "note"),
            "duty_date LIKE ?", arrayOf("$yearMonthPrefix%"), null, null, "duty_date ASC"
        )
        try {
            while (cursor.moveToNext()) {
                val record = HajriRecord(
                    date = cursor.getString(0),
                    dayMarked = cursor.getInt(1) == 1,
                    dayTime = cursor.getString(2),
                    nightMarked = cursor.getInt(3) == 1,
                    nightTime = cursor.getString(4),
                    status = cursor.getString(5),
                    note = cursor.getString(6)
                )
                result[record.date] = record
            }
        } finally {
            cursor.close()
        }
        return result
    }

    fun getAllRecords(): List<HajriRecord> {
        val records = mutableListOf<HajriRecord>()
        val cursor = readableDatabase.query(
            "attendance_records",
            arrayOf("duty_date", "day_marked", "day_time", "night_marked", "night_time", "status", "note"),
            null, null, null, null, "duty_date ASC"
        )
        try {
            while (cursor.moveToNext()) {
                records += HajriRecord(
                    date = cursor.getString(0),
                    dayMarked = cursor.getInt(1) == 1,
                    dayTime = cursor.getString(2),
                    nightMarked = cursor.getInt(3) == 1,
                    nightTime = cursor.getString(4),
                    status = cursor.getString(5),
                    note = cursor.getString(6)
                )
            }
        } finally { cursor.close() }
        return records
    }

    companion object {
        private const val DATABASE_VERSION = 1
        private const val TAG = "AutoHajriDB"
    }
}
