package com.autohajri.tracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import java.security.MessageDigest
import java.util.Calendar
import java.util.concurrent.TimeUnit

class GeofenceBroadcastReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        Thread({
            try {
                handleGeofenceEvent(context.applicationContext, intent)
            } catch (error: Exception) {
                Log.e("AutoHajriFence", "Geofence event processing failed", error)
            } finally {
                pending.finish()
            }
        }, "AutoHajri-Geofence").start()
    }

    private fun handleGeofenceEvent(context: Context, intent: Intent) {
        val event = GeofencingEvent.fromIntent(intent) ?: return
        if (event.hasError()) {
            LocalEventJournal(context).use { journal ->
                journal.append(
                    eventId = "geofence-error-${event.errorCode}-${System.currentTimeMillis()}",
                    eventType = "ERROR",
                    eventTimeMs = System.currentTimeMillis(),
                    distanceMeters = null,
                    accuracyMeters = null,
                    outcome = "REJECTED",
                    detail = "Geofencing API error ${event.errorCode}"
                )
            }
            return
        }

        val store = AttendanceStore(context)
        val cfg = store.getConfig()
        if (!cfg.isSet) return

        val transition = event.geofenceTransition
        val loc = event.triggeringLocation
        val now = System.currentTimeMillis()
        val locationAge = loc?.let { now - it.time }
        val elapsedLocationAge = loc?.let {
            if (it.elapsedRealtimeNanos > 0L) SystemClock.elapsedRealtime() - it.elapsedRealtimeNanos / 1_000_000L
            else Long.MAX_VALUE
        }
        val rawDistance = if (loc != null) {
            store.calculateDistanceMeters(loc.latitude, loc.longitude, cfg.lat, cfg.lng)
        } else null
        val accuracy = loc?.takeIf { it.accuracy > 0f }?.accuracy
        val wifiMatched = WifiAnchorHelper.isConnectedToAnchoredWifi(context)
        val effectiveDistance = if (rawDistance != null && accuracy != null) {
            ShiftPolicy.effectiveDistanceMeters(rawDistance, accuracy, wifiMatched)
        } else rawDistance

        val eventType = when (transition) {
            Geofence.GEOFENCE_TRANSITION_ENTER -> "ENTER"
            Geofence.GEOFENCE_TRANSITION_EXIT -> "EXIT"
            Geofence.GEOFENCE_TRANSITION_DWELL -> "DWELL"
            else -> "UNKNOWN_$transition"
        }
        val geofenceIds = event.triggeringGeofences.orEmpty().map { it.requestId }.sorted().joinToString(",")
        val eventFingerprint = "${eventType}|${loc?.time ?: now}|${loc?.latitude ?: 0.0}|${loc?.longitude ?: 0.0}|$geofenceIds"
        val eventId = MessageDigest.getInstance("SHA-256")
            .digest(eventFingerprint.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

        val maxAcc = if (wifiMatched) 220f else 150f
        val validFreshLocation = loc != null && loc.accuracy > 0f &&
            accuracy != null && accuracy <= maxAcc &&
            locationAge != null && locationAge in -TimeUnit.MINUTES.toMillis(2)..TimeUnit.MINUTES.toMillis(10) &&
            elapsedLocationAge != null && elapsedLocationAge in 0L..TimeUnit.MINUTES.toMillis(10) &&
            loc.latitude.isFinite() && loc.longitude.isFinite() &&
            loc.latitude in -90.0..90.0 && loc.longitude in -180.0..180.0

        val insideGeofence = rawDistance != null && accuracy != null &&
            ShiftPolicy.isInsideDutyZone(rawDistance, accuracy, cfg.radiusMeters, wifiMatched)

        if (validFreshLocation && insideGeofence && loc != null) {
            GuardianEngine.recordValidLocationEvidence(context, loc.time, insideDutyZone = true)
        }

        val journal = LocalEventJournal(context)
        val inserted = try {
            journal.append(
                eventId = eventId,
                eventType = eventType,
                eventTimeMs = loc?.time ?: now,
                distanceMeters = effectiveDistance,
                accuracyMeters = accuracy,
                outcome = if (validFreshLocation && insideGeofence) "EVIDENCE_VALID" else "EVIDENCE_REJECTED",
                detail = when {
                    loc == null -> "Missing triggering location"
                    !validFreshLocation -> "Stale, future-dated, inaccurate or invalid location fix"
                    !insideGeofence -> "Triggering fix is outside configured radius (raw=${rawDistance?.toInt()}m)"
                    else -> "Fresh location evidence accepted (eff=${effectiveDistance?.toInt()}m, wifi=$wifiMatched)"
                }
            )
        } catch (journalError: Exception) {
            Log.w("AutoHajriFence", "Event journal unavailable; using attendance idempotency", journalError)
            true
        } finally {
            journal.close()
        }
        if (!inserted) return

        when (transition) {
            Geofence.GEOFENCE_TRANSITION_ENTER -> {
                if (validFreshLocation && insideGeofence && effectiveDistance != null && loc != null) {
                    store.saveLastRadarCheck(effectiveDistance, true)
                    store.primeEntrySessionFromGeofence(loc.time, effectiveDistance)
                    ActiveDwellVerificationWorker.scheduleAfterEnter(context, cfg.dwellMinutes)
                    GatePunchTrigger.triggerIfNeededOnApproach(context, effectiveDistance)
                }
            }
            Geofence.GEOFENCE_TRANSITION_EXIT -> {
                if (validFreshLocation && rawDistance != null && loc != null) {
                    val stillInside = insideGeofence
                    store.saveLastRadarCheck(effectiveDistance ?: rawDistance, stillInside)
                    if (!stillInside) {
                        val (reverted, revMsg) = store.evaluateShortVisitExitReversal(rawDistance, loc.time)
                        if (reverted) {
                            NotificationHelper.show(context, "Short Visit Ignored", revMsg, id = 1005)
                        }
                        store.resetPresenceSessionForCurrentShift()
                    }
                }
            }
            Geofence.GEOFENCE_TRANSITION_DWELL -> {
                if (!validFreshLocation || !insideGeofence || loc == null || effectiveDistance == null) return
                store.saveLastRadarCheck(effectiveDistance, true)
                val eventCalendar = Calendar.getInstance().apply { timeInMillis = loc.time }
                val (marked, msg) = store.recordAutoArrival(
                    cal = eventCalendar,
                    sourceTag = "Verified Geofence Dwell ${cfg.dwellMinutes}m"
                )
                try {
                    LocalEventJournal(context).use { decisionJournal ->
                        decisionJournal.append(
                            eventId = "decision_$eventId",
                            eventType = "ATTENDANCE_DECISION",
                            eventTimeMs = loc.time,
                            distanceMeters = effectiveDistance,
                            accuracyMeters = accuracy,
                            outcome = if (marked) "COMMITTED" else "NOT_COMMITTED",
                            detail = msg
                        )
                    }
                } catch (journalError: Exception) {
                    Log.w("AutoHajriFence", "Could not journal attendance decision", journalError)
                }
                if (marked) {
                    NotificationHelper.show(context, "Auto Hajri Marked", msg, id = 1001)
                }
            }
        }
    }
}
