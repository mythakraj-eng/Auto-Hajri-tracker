# Firebase setup (required to activate cloud sync)

Firebase integration is included, but this source ZIP cannot be connected to a Firebase project without the project owner's configuration.

1. Create a Firebase project in https://console.firebase.google.com/.
2. Add an Android app with package name `com.autohajri.tracker`.
3. Enable **Authentication > Sign-in method > Anonymous**.
4. Create a **Cloud Firestore** database.
5. Download the project's `google-services.json` and put it at `app/google-services.json` (same folder as `app/build.gradle.kts`). Do not edit the example file as a substitute.
6. Publish the root `firestore.rules` rules to Firestore.
7. Sync Gradle and build the app.

The Google Services Gradle plugin is applied automatically only when `app/google-services.json` exists. Without it, the app stays in local-only mode and attendance continues to work.

## What syncs
- One profile document (display name and phone number).
- Attendance records, including shift flags, status, notes and duty date.
- A Firestore snapshot listener keeps the local attendance mirror aligned with cloud records for the same Firebase installation identity.

## Identity and privacy limitations
- The app uses Firebase Anonymous Authentication. Each installation receives its own Firebase UID.
- The one-time phone field is profile information only; it is **not verified by SMS/OTP** and is not used as a sign-in credential.
- Anonymous UID means reinstalling the app or moving to another phone does not automatically restore the same cloud identity. Cross-device account recovery/sync requires adding verified phone authentication or another sign-in method.
- The local SQLite database remains authoritative for attendance. Firebase is an optional cloud mirror; network failure never blocks local attendance.
- Raw GPS coordinates and work-location coordinates are not uploaded by this integration.
- Firestore rules restrict each anonymous UID to its own user document and attendance subcollection.

Before public release, enable Firebase App Check (Play Integrity for production), set budget alerts, review data retention, publish a privacy policy, and test rules with the Firebase Emulator Suite. Do not ship permissive test rules.
