# SnapVault release rules: shrink the APK while keeping framework/library entry points.

-keepattributes Signature, InnerClasses, EnclosingMethod, *Annotation*

# OkHttp / Okio (consumer rules mostly cover this; be explicit for safety)
-dontwarn okhttp3.**
-dontwarn okio.**
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }

# Coroutines service discovery
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-dontwarn kotlinx.coroutines.**

# Coil
-dontwarn coil.**

# App entry points
-keep class com.vidgrab.app.VidGrabApp { *; }
-keep class com.vidgrab.app.MainActivity { *; }
-keep class com.vidgrab.app.download.DownloadService { *; }
