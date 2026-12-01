# Auto Hajri Pro V7.0 — Intelligent Guardian / Offline-First Attendance

V5 is an engineering upgrade of the supplied V4 Android project. Each installation is independent: attendance is evaluated and stored locally on that phone. No account, employer server, cloud connection, or internet connection is required for daily attendance decisions.

## User experience

- Minimal dashboard and monthly attendance calendar.
- One primary manual action: **Change Work Location**.
- No daily check-in or check-out controls.
- GPS/geofence monitoring is automatic after the user grants the required Android location permissions and sets a work location.

## Preserved V4 attendance rules

- Day shift: 08:00–20:00.
- Night shift: 20:00–08:00.
- Early arrival window: 07:15–07:59 maps to the current date's Day shift.
- 00:00–07:14 maps to the previous duty date's Night shift.
- 15-minute default geofence dwell.
- Duplicate arrival suppression for meal/tea breaks.
- Double Hajri when both shifts on the same duty date are marked.
- Shift-change classification across adjacent duty dates.
- Weekly-off-aware Auto Absent reconciliation.

## V5 engineering changes

### Local persistence

- Attendance records now use a device-local SQLite database with a primary key on duty date and transactional writes.
- Existing V4 `records_json` SharedPreferences data is migrated once into SQLite.
- The legacy JSON is retained; migration failures are logged and the original source data is not overwritten.
- A separate append-only local SQLite event journal records geofence evidence and attendance decisions. It stores distance/accuracy and event metadata, not raw coordinates.
- No network client or cloud sync is included.

### Location and event safety

- Geofence DWELL cannot mark attendance if the triggering location is absent, stale, future-dated, inaccurate, invalid, or outside the configured radius.
- The event timestamp is used for shift/date resolution rather than receiver delivery time.
- Repeated geofence deliveries are deduplicated through deterministic journal event IDs.
- Location changes register the new geofence before removing the previous registered geofence.
- New work-location settings are saved only after Play Services confirms geofence registration.
- Cached `lastLocation` is not used as proof of current presence.

### Presence and recovery

- Continuous shift-rollover verification uses monotonic elapsed time, requires a later fresh sample, and resets the dwell chain after an outside-zone sample or a long sample gap.
- Geofences are re-registered after boot, package replacement, and device time/timezone changes when permissions are available.
- Periodic WorkManager is used for reconciliation and rollover sampling, not treated as an exact timer.
- Auto Absent is conservative: a date is not marked absent if the guardian has a long execution gap, background location permission is unavailable, device location is disabled, geofence registration is not confirmed, or monitoring has not been established for that date.

### Privacy and security

- Attendance remains local to the installation.
- Android app backup is disabled by default to avoid copying work-location coordinates and attendance history into ordinary device backups.
- No ads, tracking SDK, analytics upload, or remote account system is included.
- The event journal is tamper-evident in design, not tamper-proof against rooted/compromised devices.

## Build

Open the `ah_v3` directory in Android Studio or run:

```bash
gradle testDebugUnitTest assembleDebug
```

The project uses Android Gradle Plugin 8.5.2, Kotlin 1.9.24, JDK 17, compile/target SDK 34, and min SDK 24.

## Important deployment limitations

No ordinary Android app can guarantee 100% location detection. Android may delay geofence delivery, restrict background execution, or stop processes due to user force-stop, OEM battery controls, missing permissions, disabled location services, device shutdown, or unavailable Google Play Services. A missed/uncertain interval must remain uncertain; the app must not fabricate presence.

This V5 source has not yet passed a full Android Gradle build or physical-device test in this environment because an Android SDK/Gradle installation is unavailable here. Before public release, run the Gradle build and the device matrix described in `PRODUCTION_CHECKLIST.md`.


## Firebase cloud sync and one-time profile

See `FIREBASE_SETUP.md`. The app asks once for a name and phone number, saves them locally, and mirrors the profile and attendance records to Firestore when a Firebase project config is supplied. The phone number is not OTP-verified. Local attendance continues without Firebase or internet.

## V6 — Guardian Engine (Balanced / Fallback / Adaptive)

V6 preserves the V5.1 attendance rules, SQLite records, event journal, geofencing, one-time profile prompt and optional Firebase sync. It adds a recovery-oriented Guardian Engine rather than attempting to keep a process permanently alive.

### Guardian Engine behaviour

- A unique WorkManager reconciliation task runs on Android's inexact periodic schedule (15-minute minimum interval); execution is not guaranteed at an exact time.
- Adaptive location checkpoints are due in randomized 90–150 minute windows. A checkpoint requests a balanced-power fresh location fix and rejects stale, inaccurate or invalid fixes. It never uses cached `lastLocation` as proof.
- The existing continuous-presence sampling is limited to the 07:30–08:30 and 19:30–20:30 shift-boundary windows to reduce routine GPS use while preserving the V5 rollover path.
- Geofence and valid in-zone location events update the local Guardian evidence timestamp.
- Dashboard health reports permission, location-service, geofence-registration and delayed-worker states.
- When automated location evidence has been missing for at least two hours and the current shift is not marked, a notification can ask the worker for a one-tap fallback confirmation. A two-hour cooldown prevents repeated prompts.
- A fallback response is journaled as `SELF_REPORTED_NOT_GPS_VERIFIED`. It does not create PRESENT, DOUBLE or any GPS attendance record.
- Boot, package replacement and time/timezone change schedule both reconciliation workers and attempt geofence re-registration.

### Android limitations

WorkManager, geofence delivery and background location can be delayed or suppressed by Doze, OEM battery managers, permission changes, device shutdown and user force-stop. Force-stop cannot be bypassed by an ordinary app. The app recovers when Android delivers an eligible event or the user launches it again. A missed check is never evidence of absence. Test the APK on physical devices before production rollout.


## V7 — Intelligent Guardian / Evidence Fusion

V7 is an incremental upgrade over the V6 Guardian baseline. It preserves the original shift rules, SQLite attendance records, geofence flow, Firebase profile/sync option and dashboard.

### Added intelligence

- **Correct fallback decision:** a fresh GPS fix outside the duty radius is recorded as outside-zone evidence, never as attendance, and no longer suppresses the human-confirmation fallback. The fallback is evaluated after every checkpoint; an in-zone fix refreshes the evidence timer.
- **Evidence-state model:** the Guardian can distinguish VERIFIED (an attendance record was actually committed), PROBABLE (recent in-zone location evidence), SELF_CONFIRMED (a recent user response), OUTSIDE_ZONE and UNCERTAIN. A self-confirmation never becomes GPS attendance and a confidence label never bypasses the existing dwell/duplicate rules.
- **Adaptive battery strategy:** balanced checkpoints use a longer interval in Battery Saver and at critically low battery. These are due windows, not exact alarms; WorkManager remains Android-scheduled and inexact.
- **Predictive integrity check:** compares wall-clock movement with Android's monotonic elapsed clock. A discontinuity is journaled and the affected current/previous duty dates are marked incomplete so Auto Absent cannot infer absence from potentially corrupted dates.
- **Geofence self-healing:** when the local registration flag is missing and required permissions are available, Guardian retries registration no more often than every six hours. A stale in-flight recovery lock expires after 15 minutes if the process is killed before the Play Services callback.
- **Checkpoint audit trail:** missing fixes, permission failures, rejected stale/inaccurate fixes and provider exceptions are recorded in the local event journal without storing raw coordinates.
- **Offline-first sync retry:** Guardian re-invokes the existing Firebase local-record sync path during reconciliation. Firebase remains optional; local SQLite is authoritative for on-device attendance.

### Important limits and privacy

- Android does not allow an ordinary app to defeat Force Stop, guarantee exact background execution, or bypass OEM battery controls. V7 does not use hidden keep-alive loops, alarm abuse, or permission circumvention.
- Battery-aware sampling trades power for more frequent fresh evidence; it cannot guarantee a GPS fix while indoors, offline, powered off, permission-revoked or force-stopped.
- No fleet telemetry is enabled. Device/model/location diagnostics remain local; any future fleet analytics must be explicit opt-in and aggregate-only.
- A fresh outside-zone fix is evidence about the device's location at that moment, not proof that the worker is absent. Only existing attendance rules can commit attendance; uncertain monitoring intervals remain uncertain.
- Clock-integrity anomaly is surfaced in the dashboard. The affected dates are conservatively blocked from Auto Absent; they require review rather than an automatic absence decision.

### V7 validation status

The source package has been statically checked for manifest/XML validity, Kotlin source structure, required V7 symbols and ZIP integrity. A full Gradle compile, Android lint, Firebase integration test and physical-device/OEM matrix have not been run in this environment. Do not deploy to a workforce until those tests pass on real devices.
