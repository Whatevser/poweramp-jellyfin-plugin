# Keep Android entry points, DocumentsProvider, BroadcastReceiver, and WorkManager workers
-keep class com.powerfin.bridge.PowerfinApp { *; }
-keep class com.powerfin.bridge.ui.MainActivity { *; }
-keep class com.powerfin.bridge.provider.** { *; }
-keep class com.powerfin.bridge.poweramp.** { *; }
-keep class com.powerfin.bridge.workers.** { *; }

# Keep WorkManager CoroutineWorker constructors invoked via reflection
-keepclassmembers class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Suppress benign optional platform warnings from OkHttp / Conscrypt on Android
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**
-dontwarn kotlin.annotations.jvm.**
