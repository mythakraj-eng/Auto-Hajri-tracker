# Auto Hajri Pro V11.5 — R8 / ProGuard Hardening Rules

# Keep all AndroidManifest entrypoints (Activities, Services, Receivers, Workers)
-keep public class * extends android.app.Activity
-keep public class * extends android.app.Service
-keep public class * extends android.content.BroadcastReceiver
-keep public class * extends androidx.work.Worker
-keep public class * extends androidx.work.ListenableWorker

# Keep Parcelable / Serializable / BuildConfig
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}
-keep class com.autohajri.tracker.BuildConfig { *; }

# Keep Google Play Services Location callbacks
-keep class com.google.android.gms.location.** { *; }
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**

# Preserve line numbers for clean crash stacktraces
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
