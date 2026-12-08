# Auto Hajri Pro V6 — Build and verification notes

## Project
Open this directory (`ah_v3`) in Android Studio with JDK 17 and Android SDK 34.

## Build commands
```bash
gradle testDebugUnitTest --no-daemon
gradle assembleDebug --no-daemon
```

The GitHub Actions workflow in `.github/workflows/build-apk.yml` is updated to build and publish the V6 debug APK artifact.

## Verification status for this package
- Android manifest XML: parsed successfully.
- Main layout XML: parsed successfully.
- Kotlin source delimiter/structure checks: passed.
- Full Gradle compilation and Android unit tests: not run in this environment because Gradle and the Android SDK are not installed here.

Do not treat this source package as a signed production release. Complete the Gradle build, Firebase project configuration, physical-device battery/Doze/OEM matrix, and privacy review before rollout.
