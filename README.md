# Auto Hajri — Standalone Android App

Automatic personal attendance (Hajri) app for Android:
- **Auto-Present:** Uses background GPS Geofencing to mark **Present** automatically when you arrive at your duty location.
- **Auto-Absent:** Uses WorkManager to automatically mark **Absent** if you don't arrive before your shift cutoff time (skipping your selected week-off).

## GitHub par APK kaise banayein (Bina Android Studio ke)

1. GitHub.com par ek **New Repository** banayein (jaise `auto-hajri-app`).
2. Is `.zip` ko extract karein aur saari files (including `.github` folder) us repository mein upload/push karein.
3. Repository ke **Actions** tab mein jayein — **Build Auto Hajri APK** workflow apne aap chalega (2–4 minute lagenge).
4. Workflow green hone ke baad us par click karein aur **Artifacts** section se **`AutoHajri-APK`** download karein.
5. Zip ke andar `app-debug.apk` milega — use apne Android phone mein install karein!
