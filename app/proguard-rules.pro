# NetworkMonitor Android ProGuard / R8 Keep Rules

-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable

# Domain & Serialization Models
-keep class com.myapps.networkmonitor.core.model.** { *; }
-keepclassmembers class * {
    @kotlinx.serialization.SerialName <fields>;
}
-keepclassmembers,includedescriptorclasses class com.myapps.networkmonitor.**$$serializer {
    *;
}
-keepclassmembers class com.myapps.networkmonitor.** {
    *** Companion;
}

# Room Database Entities, DAOs, and Generated Implementations
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Database class * { *; }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }
-keep class com.myapps.networkmonitor.core.database.*_Impl { *; }

# Hilt & WorkManager Workers
-keep class dagger.hilt.** { *; }
-keep class * extends androidx.work.CoroutineWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class com.myapps.networkmonitor.core.analytics.DatabasePruneWorker { *; }
-keep class com.myapps.networkmonitor.core.updater.UpdateCheckWorker { *; }
-keep class com.myapps.networkmonitor.service.BootRecoveryWorker { *; }
-keep class com.myapps.networkmonitor.core.analytics.DatabasePruneWorker_AssistedFactory { *; }
-keep class com.myapps.networkmonitor.core.updater.UpdateCheckWorker_AssistedFactory { *; }
-keep class com.myapps.networkmonitor.service.BootRecoveryWorker_AssistedFactory { *; }

# WebView JS Capture Bridge
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Google Tink Crypto Primitives
-keep class com.google.crypto.tink.** { *; }
