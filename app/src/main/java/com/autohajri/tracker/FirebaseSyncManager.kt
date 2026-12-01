package com.autohajri.tracker

import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.android.gms.tasks.Task
import com.google.firebase.auth.AuthResult

/**
 * Optional cloud mirror. Local SQLite remains authoritative and attendance never waits for Firebase.
 * Each installation gets its own anonymous Firebase UID; name/phone are profile fields, not proof
 * of phone ownership. Cross-device identity requires a separate verified sign-in flow.
 */
class FirebaseSyncManager private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val configured = try {
        if (FirebaseApp.getApps(appContext).isEmpty()) FirebaseApp.initializeApp(appContext)
        FirebaseApp.getApps(appContext).isNotEmpty()
    } catch (e: Exception) {
        Log.w(TAG, "Firebase is not configured; local-only mode remains active", e)
        false
    }
    private val auth: FirebaseAuth? = if (configured) FirebaseAuth.getInstance() else null
    private val firestore: FirebaseFirestore? = if (configured) FirebaseFirestore.getInstance() else null
    @Volatile private var listener: ListenerRegistration? = null
    @Volatile private var signInTask: Task<AuthResult>? = null

    fun isConfigured(): Boolean = configured

    private fun withUser(onReady: (String) -> Unit) {
        val firebaseAuth = auth ?: return
        val current = firebaseAuth.currentUser
        if (current != null) { onReady(current.uid); return }
        // Share one in-flight anonymous sign-in. Without this, a burst of attendance writes
        // could create multiple anonymous Firebase users for the same installation.
        val task = synchronized(this) {
            signInTask ?: firebaseAuth.signInAnonymously().also { signInTask = it }
        }
        task.addOnSuccessListener { result ->
            result.user?.uid?.let(onReady)
        }.addOnFailureListener {
            synchronized(this) { signInTask = null }
            Log.w(TAG, "Anonymous Firebase sign-in failed; local records remain safe", it)
        }
    }

    fun syncProfile(name: String, phone: String) {
        withUser { uid ->
            val data = hashMapOf<String, Any>(
                "displayName" to name,
                "phoneNumber" to phone,
                "profileUpdatedAt" to FieldValue.serverTimestamp(),
                "schemaVersion" to 1
            )
            firestore?.collection("users")?.document(uid)?.set(data)
                ?.addOnFailureListener { Log.w(TAG, "Profile sync failed; local profile is retained", it) }
        }
    }

    fun syncRecord(record: HajriRecord) {
        withUser { uid ->
            val data = hashMapOf<String, Any>(
                "dutyDate" to record.date,
                "dayMarked" to record.dayMarked,
                "dayTime" to record.dayTime,
                "nightMarked" to record.nightMarked,
                "nightTime" to record.nightTime,
                "status" to record.status,
                "note" to record.note,
                "updatedAt" to FieldValue.serverTimestamp(),
                "schemaVersion" to 1
            )
            firestore?.collection("users")?.document(uid)
                ?.collection("attendance")?.document(record.date)?.set(data)
                ?.addOnFailureListener { Log.w(TAG, "Attendance sync failed; local record is retained", it) }
        }
    }

    fun syncAllLocalRecords() {
        if (!configured) return
        val db = LocalAttendanceDatabase(appContext)
        val records = try { db.getAllRecords() } catch (e: Exception) {
            Log.e(TAG, "Could not read local records for cloud sync", e); emptyList()
        }
        records.forEach(::syncRecord)
        db.close()
    }

    /** Listen for this installation's cloud mirror and merge snapshots into SQLite. */
    fun startRealtimeListener() {
        if (!configured || listener != null) return
        withUser { uid ->
            if (listener != null) return@withUser
            listener = firestore?.collection("users")?.document(uid)
                ?.collection("attendance")?.addSnapshotListener { snapshot, error ->
                    if (error != null) { Log.w(TAG, "Realtime sync listener error", error); return@addSnapshotListener }
                    if (snapshot == null) return@addSnapshotListener
                    val db = LocalAttendanceDatabase(appContext)
                    try {
                        for (doc in snapshot.documents) {
                            val date = doc.getString("dutyDate") ?: doc.id
                            val record = HajriRecord(
                                date = date,
                                dayMarked = doc.getBoolean("dayMarked") ?: false,
                                dayTime = doc.getString("dayTime") ?: "",
                                nightMarked = doc.getBoolean("nightMarked") ?: false,
                                nightTime = doc.getString("nightTime") ?: "",
                                status = doc.getString("status") ?: "UNKNOWN",
                                note = doc.getString("note") ?: ""
                            )
                            db.save(record)
                        }
                    } catch (e: Exception) { Log.e(TAG, "Realtime record merge failed", e) }
                    finally { db.close() }
                }
        }
    }

    fun stopRealtimeListener() { listener?.remove(); listener = null }

    companion object {
        private const val TAG = "AutoHajriFirebase"
        @Volatile private var instance: FirebaseSyncManager? = null
        fun get(context: Context): FirebaseSyncManager = instance ?: synchronized(this) {
            instance ?: FirebaseSyncManager(context).also { instance = it }
        }
    }
}
