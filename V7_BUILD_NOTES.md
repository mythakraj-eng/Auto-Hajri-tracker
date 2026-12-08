# Auto Hajri Pro V7 Build Notes

- Based on the actual V6 Guardian Android source package.
- Preserves the existing attendance data model, shift policy, Firebase integration and UI.
- App version: 7.0 (versionCode 8).
- Recommended build: `gradle testDebugUnitTest assembleDebug` with JDK 17 and Android SDK 34.
- `google-services.json` is required only if Firebase cloud sync is desired; local attendance works without it.
- Gradle compilation and device testing were not possible in the packaging environment; see README and PRODUCTION_CHECKLIST.
